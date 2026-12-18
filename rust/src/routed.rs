//! Routing with rules: the decision taken for an intent, the exchange rates locked for it, and
//! the attempts it starts.
//!
//! With no routing rules anywhere, nothing here runs: routing is exactly 0.2's. With rules, an
//! intent's plan (which rules matched, the route, the constraints, the resolved country) is taken
//! once, stored on the intent, and reused by every later call; the facts of the moment (circuits,
//! credentials, rates) are applied again each time. Rates are locked per intent and currency for
//! `EGYPAY_FX_QUOTE_TTL` seconds.

use laravel::db::{Values, col};
use laravel::time::SignedDuration;
use serde_json::Value;

use crate::checkout::{CheckoutRequest, new_reference};
use crate::error::{Error, Result};
use crate::fx::Rate;
use crate::money::{Currency, Money};
use crate::payments::{Payments, StartedPayment};
use crate::routing::{
    Candidate, Decision, EvaluateOptions, GatewayFact, GatewayFacts, Limit, MergedRules, Plan,
    RoutingContext, RuleLayer, SkippedGateway, merge, plan, refilter,
};
use crate::scope::Owner;
use crate::store::{self, PaymentIntent, QUOTES, RoutedColumns};

/// A locked exchange rate.
#[derive(Debug, Clone, laravel::db::FromRow)]
struct QuoteRow {
    id: i64,
    reference: String,
    generation: i64,
    base_currency: String,
    presentment_currency: String,
    rate: String,
    per: String,
    rate_date: Option<String>,
    rate_provider: String,
    expires_at: laravel::time::Timestamp,
}

impl QuoteRow {
    fn rate(&self) -> Option<Rate> {
        let mut rate = Rate::new(
            Currency::new(&self.base_currency).ok()?,
            Currency::new(&self.presentment_currency).ok()?,
            self.rate.clone(),
            self.per.clone(),
        )
        .ok()?;
        rate.on.clone_from(&self.rate_date);
        rate.provider.clone_from(&self.rate_provider);
        Some(rate)
    }
}

/// The routing state of an intent, ready to use.
pub(crate) struct Routing {
    pub plan: Plan,
    pub decision: Decision,
    quotes: Vec<(String, i64, String)>,
}

impl Routing {
    /// The stored quote behind a candidate's rate.
    fn quote_for(&self, currency: &str) -> Option<(i64, String)> {
        self.quotes
            .iter()
            .find(|(code, _, _)| code == currency)
            .map(|(_, id, reference)| (*id, reference.clone()))
    }

    fn columns(&self, intent: &PaymentIntent, candidate: &Candidate) -> RoutedColumns {
        let converted = candidate.currency != intent.amount.currency.code();
        RoutedColumns {
            base_amount: converted.then(|| intent.amount.clone()),
            fx_quote_id: if converted {
                self.quote_for(&candidate.currency).map(|(id, _)| id)
            } else {
                None
            },
            routing_rule: self.decision.route_rule.clone(),
        }
    }
}

/// A surcharge from the rules for `gateway`/`method` on `amount` (presentment currency).
fn rule_surcharge(
    plan: &Plan,
    gateway: &str,
    method: Option<&str>,
    amount: &Money,
) -> Result<Money> {
    let mut total = Money::new(0, amount.currency.clone());
    let Some(specs) = &plan.surcharge else {
        return Ok(total);
    };
    let code = amount.currency.code();
    for spec in specs {
        if spec.gateway.as_deref().is_some_and(|g| g != gateway)
            || spec.method.as_deref().is_some_and(|m| Some(m) != method)
            || spec
                .currency
                .as_deref()
                .is_some_and(|c| !c.eq_ignore_ascii_case(code))
        {
            continue;
        }
        let in_currency = |spec: &Option<crate::routing::rules::MoneySpec>| {
            spec.as_ref()
                .filter(|money| money.currency.eq_ignore_ascii_case(code))
                .and_then(|money| money.minor.parse::<i64>().ok())
        };
        let mut part: i64 = 0;
        if let Some(bps) = spec.bps.as_deref().and_then(|b| b.parse::<i64>().ok()) {
            // Half-up on the basis points, like the fee schedule.
            part = part.saturating_add(
                i64::try_from((i128::from(amount.minor) * i128::from(bps) + 5_000) / 10_000)
                    .unwrap_or(i64::MAX),
            );
        }
        if let Some(fixed) = in_currency(&spec.fixed) {
            part = part.saturating_add(fixed);
        }
        if let Some(min) = in_currency(&spec.min) {
            part = part.max(min);
        }
        if let Some(max) = in_currency(&spec.max) {
            part = part.min(max);
        }
        total.minor = total.minor.saturating_add(part.max(0));
    }
    Ok(total)
}

fn kinds(request: &CheckoutRequest) -> Vec<String> {
    request
        .methods
        .iter()
        .map(|method| method.kind().to_owned())
        .collect()
}

impl Payments {
    /// The routing rule layers for `owner` from every source: the central ones, and for a tenant
    /// its own.
    pub(crate) async fn rule_layers(&self, owner: &Owner) -> Result<Vec<RuleLayer>> {
        let sources = self.egypay().rules_sources();
        let mut owners = vec![Owner::Central];
        if !owner.is_central() {
            owners.push(owner.clone());
        }
        let mut layers = Vec::new();
        for layer_owner in owners {
            for source in sources.iter() {
                let found = if source.uses_storage() {
                    let source = source.clone();
                    let scoped = layer_owner.clone();
                    self.in_storage(&layer_owner, async move { source.rules(&scoped).await })
                        .await?
                } else {
                    source.rules(&layer_owner).await?
                };
                layers.extend(found);
            }
        }
        Ok(layers)
    }

    /// The merged routing rules of this scope (locked central rules, then the tenant's, then the
    /// rest of the central ones). With none anywhere, [`MergedRules::is_legacy`] is true and
    /// routing is exactly 0.2's.
    ///
    /// # Errors
    ///
    /// A source's error (for example configured rules that don't parse: routing fails closed).
    pub async fn routing_rules(&self) -> Result<MergedRules> {
        let owner = self.owner();
        self.merged_rules(&owner).await
    }

    pub(crate) async fn merged_rules(&self, owner: &Owner) -> Result<MergedRules> {
        let layers = self.rule_layers(owner).await?;
        let (merged, diagnostics) = merge(&layers);
        for diagnostic in diagnostics {
            tracing::warn!(code = %diagnostic.code, rule = ?diagnostic.rule, "egypay routing rules: {}", diagnostic.message);
        }
        Ok(merged)
    }

    /// What every gateway of `owner` can do now, for an evaluation in `base`'s currency.
    pub(crate) async fn gateway_facts(&self, owner: &Owner) -> Result<GatewayFacts> {
        let config = self.egypay().config();
        let settings = self.settings(owner).await?;
        let mut facts = GatewayFacts {
            fx: crate::routing::evaluate::FxFacts::from(&config.routing.fx),
            ..GatewayFacts::default()
        };
        facts.settings_route = match &settings {
            Some(settings) => settings.route().gateways().to_vec(),
            None if config.routing.route.is_empty() => vec![config.default.clone()],
            None => config.routing.route.clone(),
        };
        let mut names: Vec<String> = facts.settings_route.clone();
        for name in config.drivers.keys() {
            if !names.contains(name) {
                names.push(name.clone());
            }
        }
        for name in names {
            let Ok(driver) = self.driver_for(owner, &name).await else {
                continue;
            };
            let driver_config = driver.config();
            let capabilities = driver.capabilities();
            let allowed = driver_config.methods();
            let configured_currencies = driver_config.currencies();
            let currencies = match (
                capabilities.currencies.currencies.clone(),
                configured_currencies.is_empty(),
            ) {
                (None, true) => None,
                (None, false) => Some(configured_currencies.clone()),
                (Some(taken), true) => Some(taken),
                (Some(taken), false) => Some(
                    taken
                        .into_iter()
                        .filter(|c| configured_currencies.contains(c))
                        .collect(),
                ),
            };
            let mut limits = std::collections::BTreeMap::new();
            for (currency, min) in &capabilities.currencies.minimums {
                limits.insert(currency.clone(), Limit::new(Some(*min), None));
            }
            // `min_minor`/`max_minor` are in the gateway's own currency (`limits_currency`,
            // else its single configured currency, else EGP as in 0.2).
            if driver_config.min_minor().is_some() || driver_config.max_minor().is_some() {
                let currency = driver_config
                    .get("limits_currency")
                    .map(str::to_ascii_uppercase)
                    .or_else(|| {
                        (configured_currencies.len() == 1).then(|| configured_currencies[0].clone())
                    })
                    .unwrap_or_else(|| "EGP".into());
                let limit = Limit::new(driver_config.min_minor(), driver_config.max_minor());
                let merged = limits
                    .get(&currency)
                    .map_or(limit.clone(), |existing: &Limit| existing.stricter(&limit));
                limits.insert(currency, merged);
            }
            facts.gateways.insert(
                name.clone(),
                GatewayFact {
                    driver: driver_config.driver.clone(),
                    configured: driver
                        .gateway()
                        .config_keys()
                        .missing(driver_config)
                        .is_empty(),
                    enabled: driver_config.is_enabled(),
                    circuit_open: !driver.circuit_closed(),
                    methods: capabilities
                        .methods
                        .iter()
                        .filter(|m| allowed.is_empty() || allowed.iter().any(|a| a == *m))
                        .map(|m| (*m).to_owned())
                        .collect(),
                    currencies,
                    method_currencies: capabilities.currencies.method_currencies.clone(),
                    limits,
                    granularity: capabilities
                        .currencies
                        .granularity
                        .iter()
                        .map(|(c, step)| (c.clone(), step.to_string()))
                        .collect(),
                    default_currency: driver_config.get("currency").map(str::to_ascii_uppercase),
                    label: Some(driver_config.label().to_owned()),
                },
            );
        }
        Ok(facts)
    }

    /// The routing of an open intent: its stored plan (taken now when it has none and the scope
    /// has rules), with today's facts and the rates locked for it. `None`: no rules, 0.2 routing.
    pub(crate) async fn routing_for(
        &self,
        owner: &Owner,
        intent: &PaymentIntent,
        context: Option<RoutingContext>,
        methods: &[String],
    ) -> Result<Option<Routing>> {
        let template = Self::template(intent)?;
        let (plan, context) = match &intent.routing_decision {
            Some(stored) => {
                let plan: Plan = serde_json::from_value(stored.clone()).map_err(|error| {
                    Error::Config(format!("intent {} routing: {error}", intent.reference))
                })?;
                let mut context =
                    context.unwrap_or_else(|| RoutingContext::from_request(&template));
                context.amount = intent.amount.clone();
                (plan, context)
            }
            None => {
                let rules = self.merged_rules(owner).await?;
                if rules.is_legacy() {
                    return Ok(None);
                }
                let mut context =
                    context.unwrap_or_else(|| RoutingContext::from_request(&template));
                context.amount = intent.amount.clone();
                if context.scope.is_none() {
                    context.scope = Some(if owner.is_central() {
                        "central".into()
                    } else {
                        "tenant".into()
                    });
                }
                let plan = plan(
                    &rules,
                    &context,
                    crate::now().timestamp(),
                    EvaluateOptions::default(),
                );
                let plan = self.store_plan(owner, intent, plan).await?;
                (plan, context)
            }
        };
        if plan.legacy {
            return Ok(None);
        }
        let mut context = context;
        if !methods.is_empty() {
            context.methods = methods.to_vec();
        }
        let mut facts = self.gateway_facts(owner).await?;
        let quotes = self.lock_rates(owner, intent, &plan, &mut facts).await?;
        let mut decision = refilter(&plan, &context, &facts);
        for candidate in decision
            .candidates
            .iter_mut()
            .chain(decision.dropped.iter_mut())
        {
            if candidate.rate.is_some() {
                candidate.quote = quotes
                    .iter()
                    .find(|(code, _, _)| *code == candidate.currency)
                    .map(|(_, _, reference)| reference.clone());
            }
        }
        Ok(Some(Routing {
            plan,
            decision,
            quotes,
        }))
    }

    /// Store `plan` on the intent unless another request stored one first (that one wins).
    async fn store_plan(&self, owner: &Owner, intent: &PaymentIntent, plan: Plan) -> Result<Plan> {
        let id = intent.id;
        let values = Values::new()
            .set("routing_decision", store::json_text(&plan))
            .set("rules_hash", plan.rules_hash.clone())
            .set("country", plan.country.value.clone())
            .set("context", store::json_text(&plan.context))
            .set("updated_at", store::now());
        let stored = self
            .in_storage(owner, async move {
                store::table(store::INTENTS)
                    .filter(col("id").eq(id) & col("routing_decision").is_null())
                    .update(values)
                    .await?;
                store::find_intent_id(id).await
            })
            .await?;
        match stored.and_then(|intent| intent.routing_decision) {
            Some(value) => serde_json::from_value(value)
                .map_err(|error| Error::Config(format!("intent routing: {error}"))),
            None => Ok(plan),
        }
    }

    /// Lock (or reuse) a rate from the intent's currency to every currency the plan may present
    /// in, and put them in `facts`. Returns `(currency, quote id, quote reference)`.
    async fn lock_rates(
        &self,
        owner: &Owner,
        intent: &PaymentIntent,
        plan: &Plan,
        facts: &mut GatewayFacts,
    ) -> Result<Vec<(String, i64, String)>> {
        let base = intent.amount.currency.clone();
        let mut wanted = plan.fixed_currencies();
        if let Some(local) = plan
            .country
            .value
            .as_deref()
            .and_then(|country| facts.local_currency(country))
        {
            wanted.insert(local);
        }
        wanted.remove(base.code());
        let mut out = Vec::new();
        if wanted.is_empty() {
            return Ok(out);
        }
        let rates = self.egypay().rates();
        let fx = self.egypay().config().routing.fx.clone();
        let today = crate::now().date().to_string();
        for currency in wanted {
            let Ok(to) = Currency::new(&currency) else {
                continue;
            };
            let tenant = owner.key().to_owned();
            let intent_id = intent.id;
            let code = currency.clone();
            let latest = self
                .in_storage(owner, async move {
                    Ok(store::table(QUOTES)
                        .filter(
                            col("tenant_id").eq(tenant)
                                & col("intent_id").eq(intent_id)
                                & col("presentment_currency").eq(code),
                        )
                        .order_by(col("generation").desc())
                        .first::<QuoteRow>()
                        .await?)
                })
                .await?;
            let now = store::now();
            if let Some(quote) = latest.as_ref().filter(|quote| quote.expires_at > now)
                && let Some(rate) = quote.rate()
            {
                facts.rates.push(rate);
                out.push((currency, quote.id, quote.reference.clone()));
                continue;
            }
            let Some(rate) = rates.rate(&base, &to, &today).await? else {
                continue;
            };
            let generation = latest.map_or(1, |quote| quote.generation + 1);
            let reference = format!("fxq_{}", &new_reference()[4..]);
            let expires = now + SignedDuration::from_secs(fx.quote_ttl_seconds.max(60));
            let values = Values::new()
                .set("tenant_id", owner.key().to_owned())
                .set("reference", reference.clone())
                .set("intent_id", intent.id)
                .set("generation", generation)
                .set("base_minor", intent.amount.minor)
                .set("base_currency", base.code().to_owned())
                .set("presentment_currency", currency.clone())
                .set("rate", rate.rate.clone())
                .set("per", rate.per.clone())
                .set("rate_date", rate.on.clone())
                .set("rate_provider", rate.provider.clone())
                .set("rounding", fx.rounding.as_str().to_owned())
                .set(
                    "markup_bps",
                    i64::from(plan.markup_bps.unwrap_or(fx.markup_bps)),
                )
                .set("expires_at", expires)
                .set("created_at", now)
                .set("updated_at", now);
            let tenant = owner.key().to_owned();
            let intent_id = intent.id;
            let code = currency.clone();
            // A concurrent request may insert the same generation first: its quote wins.
            let quote = self
                .in_storage(owner, async move {
                    store::table(QUOTES).insert_or_ignore(values).await?;
                    Ok(store::table(QUOTES)
                        .filter(
                            col("tenant_id").eq(tenant)
                                & col("intent_id").eq(intent_id)
                                & col("presentment_currency").eq(code)
                                & col("generation").eq(generation),
                        )
                        .first::<QuoteRow>()
                        .await?)
                })
                .await?;
            if let Some(quote) = quote
                && let Some(rate) = quote.rate()
            {
                facts.rates.push(rate);
                out.push((currency, quote.id, quote.reference));
            }
        }
        Ok(out)
    }

    /// The routing decision of an intent with today's facts (with its trace), `None` when the
    /// scope has no rules.
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`], rule-source, rate-source and database errors.
    pub async fn decision(&self, intent_reference: &str) -> Result<Option<Decision>> {
        let intent = self.intent_or_fail(intent_reference).await?;
        let owner = self.owner();
        Ok(self
            .routing_for(&owner, &intent, None, &[])
            .await?
            .map(|routing| routing.decision))
    }

    /// Take the intent's routing decision again with the current rules (after a rules change, or
    /// a new country signal). Refused while an attempt is in doubt.
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`], [`Error::InvalidState`] (paid, cancelled, or an attempt the provider
    /// may hold), rule-source and database errors.
    pub async fn refresh_decision(
        &self,
        intent_reference: &str,
        context: Option<RoutingContext>,
    ) -> Result<Option<Decision>> {
        let intent = self.intent_or_fail(intent_reference).await?;
        Self::require_open(&intent)?;
        let owner = self.owner();
        // An attempt without a page (being created, or timed out) blocks any change.
        self.reusable_attempt(&owner, &intent, Some(""), None)
            .await?;
        let id = intent.id;
        self.in_storage(&owner, async move {
            store::update_intent(
                id,
                Values::new()
                    .set("routing_decision", None::<String>)
                    .set("rules_hash", None::<String>),
            )
            .await?;
            Ok(())
        })
        .await?;
        let intent = self.intent_or_fail(intent_reference).await?;
        Ok(self
            .routing_for(&owner, &intent, context, &[])
            .await?
            .map(|routing| routing.decision))
    }

    /// Evaluate the scope's rules for `context` without storing anything (a dry run; rates come
    /// from the rate source, unlocked).
    ///
    /// # Errors
    ///
    /// Rule-source and rate-source errors.
    pub async fn simulate(&self, context: &RoutingContext) -> Result<Decision> {
        let owner = self.owner();
        let rules = self.merged_rules(&owner).await?;
        let mut context = context.clone();
        if context.scope.is_none() {
            context.scope = Some(if owner.is_central() {
                "central".into()
            } else {
                "tenant".into()
            });
        }
        let plan = plan(
            &rules,
            &context,
            crate::now().timestamp(),
            EvaluateOptions { verbose: true },
        );
        let mut facts = self.gateway_facts(&owner).await?;
        let mut wanted = plan.fixed_currencies();
        if let Some(local) = plan
            .country
            .value
            .as_deref()
            .and_then(|country| facts.local_currency(country))
        {
            wanted.insert(local);
        }
        let rates = self.egypay().rates();
        let today = crate::now().date().to_string();
        for currency in wanted {
            if let Ok(to) = Currency::new(&currency)
                && to != context.amount.currency
                && let Some(rate) = rates.rate(&context.amount.currency, &to, &today).await?
            {
                facts.rates.push(rate);
            }
        }
        Ok(refilter(&plan, &context, &facts))
    }

    /// Collect `request` with the scope's routing rules and an explicit routing context (country
    /// signals, customer groups, channel…). With no rules, this is
    /// [`checkout_routed`](Self::checkout_routed).
    ///
    /// # Errors
    ///
    /// As [`checkout_routed`](Self::checkout_routed); [`Error::NoGateway`] when the rules leave
    /// no gateway.
    pub async fn checkout_routed_with(
        &self,
        request: CheckoutRequest,
        context: RoutingContext,
    ) -> Result<StartedPayment> {
        Box::pin(self.checkout_routed_inner(request, None, Some(context))).await
    }

    /// The rules path of a routed checkout; `Ok(None)` when the scope has no rules.
    pub(crate) async fn checkout_by_rules(
        &self,
        owner: &Owner,
        intent: &PaymentIntent,
        request: &CheckoutRequest,
        context: Option<RoutingContext>,
    ) -> Result<Option<StartedPayment>> {
        let methods = kinds(request);
        let Some(routing) = self.routing_for(owner, intent, context, &methods).await? else {
            return Ok(None);
        };
        let mut template = Self::template(intent)?;
        template.methods.clone_from(&request.methods);
        let mut skipped = Vec::new();
        let mut last_error = None;
        let route: Vec<Candidate> = routing.decision.route().cloned().collect();
        for candidate in &route {
            let mut attempt = template.clone();
            attempt.reference = new_reference();
            let amount = candidate.amount.clone().unwrap_or(intent.amount.clone());
            let extra = rule_surcharge(&routing.plan, &candidate.gateway, None, &amount)?;
            attempt.amount = Money::new(amount.minor.saturating_add(extra.minor), amount.currency);
            if extra.minor > 0 {
                attempt
                    .metadata
                    .insert("egypay_surcharge_minor".into(), extra.minor.into());
            }
            if let Some(rule) = &routing.decision.route_rule {
                attempt
                    .metadata
                    .insert("egypay_routing_rule".into(), Value::String(rule.clone()));
            }
            let columns = routing.columns(intent, candidate);
            let reference = attempt.reference.clone();
            match Box::pin(self.start(
                owner,
                &candidate.gateway,
                attempt,
                Some(intent),
                None,
                Some(&columns),
            ))
            .await
            {
                Ok(mut started) => {
                    started.skipped = skipped;
                    let id = intent.id;
                    started.intent = self
                        .in_storage(owner, store::find_intent_id(id))
                        .await?
                        .or_else(|| Some(intent.clone()));
                    return Ok(Some(started));
                }
                Err(error) if error.allows_failover() => {
                    tracing::warn!(gateway = %candidate.gateway, error = %error, "egypay routed past a gateway");
                    let stored = self.find(&reference).await?.is_some();
                    skipped.push(SkippedGateway {
                        gateway: candidate.gateway.clone(),
                        reason: error.to_string(),
                        reference: stored.then_some(reference),
                    });
                    last_error = Some(error);
                }
                Err(error) => return Err(error),
            }
        }
        Err(last_error.unwrap_or(Error::NoGateway))
    }

    /// The rules path of [`execute`](Self::execute): the chosen gateway must be in the decision.
    pub(crate) async fn execute_by_rules(
        &self,
        owner: &Owner,
        intent: &PaymentIntent,
        mut request: CheckoutRequest,
        gateway: &str,
        method: Option<&str>,
    ) -> Result<Option<StartedPayment>> {
        let methods: Vec<String> = method.map(|m| vec![m.to_owned()]).unwrap_or_default();
        let Some(routing) = self.routing_for(owner, intent, None, &methods).await? else {
            return Ok(None);
        };
        if let Some(rule) = routing.plan.deny.get(gateway) {
            return Err(Error::NotAllowed {
                gateway: gateway.to_owned(),
                reason: Some(format!("denied by rule {rule}")),
            });
        }
        if let Some(allowed) = &routing.plan.allow_only
            && !allowed.contains(gateway)
        {
            return Err(Error::NotAllowed {
                gateway: gateway.to_owned(),
                reason: Some("not in the rules' allow-list".into()),
            });
        }
        let Some(candidate) = routing.decision.candidate(gateway).cloned() else {
            return Err(
                match routing
                    .decision
                    .dropped
                    .iter()
                    .find(|c| c.gateway == gateway)
                {
                    Some(dropped) => Error::Unavailable {
                        driver: gateway.to_owned(),
                        reason: dropped.reason.clone().unwrap_or_default(),
                    },
                    None => Error::NotAllowed {
                        gateway: gateway.to_owned(),
                        reason: Some("not offered for this intent".into()),
                    },
                },
            );
        };
        let amount = candidate.amount.clone().unwrap_or(intent.amount.clone());
        let fees = self.egypay().fees();
        let extra = fees
            .surcharge_for(gateway, &amount, method)
            .minor
            .saturating_add(rule_surcharge(&routing.plan, gateway, method, &amount)?.minor);
        request.amount = Money::new(amount.minor.saturating_add(extra), amount.currency);
        if extra > 0 {
            request
                .metadata
                .insert("egypay_surcharge_minor".into(), extra.into());
        }
        if let Some(rule) = &routing.decision.route_rule {
            request
                .metadata
                .insert("egypay_routing_rule".into(), Value::String(rule.clone()));
        }
        let columns = routing.columns(intent, &candidate);
        let mut started =
            Box::pin(self.start(owner, gateway, request, Some(intent), None, Some(&columns)))
                .await?;
        let id = intent.id;
        started.intent = self
            .in_storage(owner, store::find_intent_id(id))
            .await?
            .or_else(|| Some(intent.clone()));
        Ok(Some(started))
    }

    /// The picker rows of the rules path, `None` when the scope has no rules.
    pub(crate) async fn options_by_rules(
        &self,
        owner: &Owner,
        intent: &PaymentIntent,
    ) -> Result<Option<Vec<crate::routing::GatewayOption>>> {
        let Some(routing) = self.routing_for(owner, intent, None, &[]).await? else {
            return Ok(None);
        };
        let fees = self.egypay().fees();
        let mut options = Vec::new();
        let rows = routing
            .decision
            .candidates
            .iter()
            .chain(routing.decision.dropped.iter())
            .filter(|c| c.reason.as_deref() != Some("not_configured"));
        for candidate in rows {
            let Ok(driver) = self.driver_for(owner, &candidate.gateway).await else {
                continue;
            };
            let config = driver.config();
            let amount = candidate.amount.clone().unwrap_or(intent.amount.clone());
            let methods: Vec<String> = if candidate.methods.is_empty() {
                driver
                    .capabilities()
                    .methods
                    .iter()
                    .map(|m| (*m).to_owned())
                    .collect()
            } else {
                candidate.methods.clone()
            };
            for method in methods {
                let extra = fees
                    .surcharge_for(&candidate.gateway, &amount, Some(&method))
                    .minor
                    .saturating_add(
                        rule_surcharge(&routing.plan, &candidate.gateway, Some(&method), &amount)?
                            .minor,
                    );
                let total = Money::new(amount.minor.saturating_add(extra), amount.currency.clone());
                let reason = candidate.reason.clone().or_else(|| {
                    (!intent.is_open()).then(|| format!("the intent is {}", intent.status))
                });
                options.push(crate::routing::GatewayOption {
                    gateway: candidate.gateway.clone(),
                    driver: config.driver.clone(),
                    label: candidate
                        .label
                        .clone()
                        .unwrap_or_else(|| config.label().to_owned()),
                    logo: config.logo().to_owned(),
                    method: method.clone(),
                    fees: fees.quote(&candidate.gateway, &total, Some(&method), false),
                    surcharge: Money::new(extra, amount.currency.clone()),
                    total,
                    min: None,
                    max: None,
                    available: candidate.available && intent.is_open(),
                    reason,
                    provider_method: None,
                    provider_charge: None,
                    provider_label: None,
                    base_amount: (amount.currency != intent.amount.currency)
                        .then(|| intent.amount.clone()),
                    rate: candidate.rate.clone(),
                    role: Some(candidate.role),
                });
            }
        }
        Ok(Some(options))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::routing::rules::RuleSet;

    fn plan_with(surcharge: Value) -> Plan {
        let rules: RuleSet = serde_json::from_value(serde_json::json!({
            "version": "1",
            "rules": [{
                "id": "s", "kind": "constrain",
                "then": { "surcharge": surcharge }
            }]
        }))
        .unwrap();
        let merged = crate::routing::merge::single(&rules);
        let context = RoutingContext::new(Money::new(10_000, Currency::new("USD").unwrap()));
        plan(
            &merged,
            &context,
            laravel::time::Timestamp::UNIX_EPOCH,
            EvaluateOptions::default(),
        )
    }

    #[test]
    fn rule_surcharge_applies_bps_fixed_and_bounds() {
        let plan = plan_with(serde_json::json!([
            { "bps": "250", "min": { "minor": "300", "currency": "USD" } },
            { "fixed": { "minor": "50", "currency": "USD" }, "gateway": "stripe" },
            { "fixed": { "minor": "999", "currency": "EGP" } }
        ]));
        let usd = Money::new(10_000, Currency::new("USD").unwrap());
        // 2.5% of 100.00 = 2.50, raised to the 3.00 minimum; +0.50 on stripe; EGP fixed ignored.
        assert_eq!(
            rule_surcharge(&plan, "stripe", None, &usd).unwrap().minor,
            350
        );
        assert_eq!(
            rule_surcharge(&plan, "paypal", None, &usd).unwrap().minor,
            300
        );
    }
}
