//! Payment intents: what is to be paid, before (and across) gateways.
//!
//! Three ways to collect one intent:
//!
//! - **Routed** — [`Payments::checkout_routed`]: try the route's gateways in order, failing over
//!   only when the provider certainly holds nothing (see [`routing`](crate::routing)).
//! - **Picker** — [`Payments::create_intent`], then [`Payments::options`] lists every gateway ×
//!   method that can take it (label, logo, surcharge, fees, limits) for the customer to choose,
//!   then [`Payments::execute`] runs the choice.
//! - **Two-step** — the same calls, from a payment page that offers wallets, reference codes,
//!   cards and the rest after the order exists.
//!
//! Every attempt is a payment of its own (its own reference, pinned to its gateway, settled only
//! by that gateway's verified callbacks or inquiries). The first paid attempt pays the intent; a
//! later paid attempt is flagged `needs_review` (the customer paid twice).

use serde_json::Value;
use sha2::{Digest as _, Sha256};

use crate::checkout::{CheckoutRequest, new_reference};
use crate::error::{Error, Result};
use crate::fees::FeeSchedule;
use crate::money::Money;
use crate::payments::{Payments, StartedPayment, started_from};
use crate::routing::{GatewayOption, Route, Selection, SkippedGateway, availability};
use crate::scope::Owner;
use crate::status::PaymentStatus;
use crate::store::{self, NewIntent, PaymentIntent, PaymentTransaction};

fn intent_fingerprint(request: &CheckoutRequest) -> String {
    let text = format!(
        "intent|{}|{}",
        request.amount.minor,
        request.amount.currency.code()
    );
    hex::encode(Sha256::digest(text.as_bytes()))
}

fn surcharge(fees: &FeeSchedule, gateway: &str, amount: &Money, method: Option<&str>) -> Money {
    fees.surcharge_for(gateway, amount, method)
}

impl Payments {
    /// Create an intent for `request` (its amount, currency, customer, items, description,
    /// metadata and options become every attempt's). With an idempotency key, the same key
    /// returns the same intent (a different amount or currency is
    /// [`Error::IdempotencyConflict`]).
    ///
    /// # Errors
    ///
    /// Validation and database errors.
    pub async fn create_intent(&self, request: CheckoutRequest) -> Result<PaymentIntent> {
        let owner = self.owner();
        self.open_intent(&owner, &request).await
    }

    pub(crate) async fn open_intent(
        &self,
        owner: &Owner,
        request: &CheckoutRequest,
    ) -> Result<PaymentIntent> {
        request.validate()?;
        let tenant = owner.key().to_owned();
        let fingerprint = intent_fingerprint(request);
        if let Some(key) = request.idempotency_key.as_deref() {
            let existing = self
                .in_storage(owner, store::find_intent_by_key(&tenant, key))
                .await?;
            if let Some(existing) = existing {
                if existing.fingerprint.as_deref() != Some(fingerprint.as_str()) {
                    return Err(Error::IdempotencyConflict(key.to_owned()));
                }
                return Ok(existing);
            }
        }
        let beneficiary = match (&request.on_behalf_of, owner) {
            (None, _) => String::new(),
            (Some(tenant), Owner::Central) if !tenant.is_empty() => {
                crate::scope::ensure_tenant(tenant).await?;
                tenant.clone()
            }
            (Some(_), _) => {
                return Err(Error::InvalidRequest(
                    "only the central application collects on behalf of a tenant".into(),
                ));
            }
        };
        let reference = format!("pi_{}", &new_reference()[4..]);
        let mut template = request.clone();
        template.reference = String::new();
        template.idempotency_key = None;
        let template = serde_json::to_value(&template).unwrap_or(Value::Null);
        let customer = serde_json::to_value(&request.customer).unwrap_or(Value::Null);
        let items = serde_json::to_value(&request.items).unwrap_or(Value::Null);
        let new = NewIntent {
            tenant_id: &tenant,
            reference: &reference,
            idempotency_key: request.idempotency_key.as_deref(),
            fingerprint: &fingerprint,
            amount: &request.amount,
            description: request.description.as_deref(),
            customer: &customer,
            items: &items,
            metadata: &request.metadata,
            template: &template,
            beneficiary_id: &beneficiary,
        };
        if let Some(intent) = self.in_storage(owner, store::insert_intent(new)).await? {
            return Ok(intent);
        }
        // Lost a race on the idempotency key.
        let key = request.idempotency_key.as_deref().unwrap_or_default();
        self.in_storage(owner, store::find_intent_by_key(&tenant, key))
            .await?
            .ok_or_else(|| Error::IdempotencyConflict(key.to_owned()))
    }

    /// An intent of this scope by reference.
    ///
    /// # Errors
    ///
    /// Database errors.
    pub async fn intent(&self, reference: &str) -> Result<Option<PaymentIntent>> {
        let owner = self.owner();
        self.in_storage(&owner, store::find_intent(owner.key(), reference))
            .await
    }

    pub(crate) async fn intent_or_fail(&self, reference: &str) -> Result<PaymentIntent> {
        self.intent(reference)
            .await?
            .ok_or_else(|| Error::NotFound(format!("payment intent `{reference}`")))
    }

    /// The attempts of an intent, oldest first.
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`] and database errors.
    pub async fn attempts(&self, intent_reference: &str) -> Result<Vec<PaymentTransaction>> {
        let intent = self.intent_or_fail(intent_reference).await?;
        let owner = self.owner();
        self.in_storage(&owner, store::attempts(intent.id)).await
    }

    /// Cancel an open intent (no new attempts start; attempts already started still settle and
    /// a late payment is flagged for review).
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`], [`Error::InvalidState`] (already paid) and database errors.
    pub async fn cancel_intent(&self, intent_reference: &str) -> Result<PaymentIntent> {
        let intent = self.intent_or_fail(intent_reference).await?;
        let owner = self.owner();
        let id = intent.id;
        self.in_storage(
            &owner,
            store::transaction(async || {
                let current = store::lock_intent(id).await?;
                if current.status == "paid" {
                    return Err(Error::InvalidState {
                        reference: current.reference.clone(),
                        status: "paid".into(),
                        operation: "cancelled".into(),
                    });
                }
                store::update_intent(
                    id,
                    laravel::db::Values::new().set("status", "cancelled".to_owned()),
                )
                .await?;
                Ok(())
            }),
        )
        .await?;
        self.intent_or_fail(intent_reference).await
    }

    pub(crate) fn template(intent: &PaymentIntent) -> Result<CheckoutRequest> {
        let mut request: CheckoutRequest = serde_json::from_value(intent.template.clone())
            .map_err(|error| Error::Config(format!("intent {}: {error}", intent.reference)))?;
        request.reference = new_reference();
        request.idempotency_key = None;
        request.amount = intent.amount.clone();
        Ok(request)
    }

    pub(crate) fn require_open(intent: &PaymentIntent) -> Result<()> {
        if intent.is_open() {
            return Ok(());
        }
        Err(Error::InvalidState {
            reference: intent.reference.clone(),
            status: intent.status.clone(),
            operation: "paid again".into(),
        })
    }

    /// An attempt of `intent` that is still open and can be shown again (same gateway and method,
    /// a page or code the customer can still use).
    pub(crate) async fn reusable_attempt(
        &self,
        owner: &Owner,
        intent: &PaymentIntent,
        gateway: Option<&str>,
        method: Option<&str>,
    ) -> Result<Option<StartedPayment>> {
        let attempts = self.in_storage(owner, store::attempts(intent.id)).await?;
        // An attempt still open without a page or code is being created, or its outcome is
        // unknown (a timeout): the provider may hold a payment, so no other attempt starts until
        // reconciliation settles it.
        if let Some(in_doubt) = attempts.iter().find(|attempt| {
            matches!(
                attempt.status,
                PaymentStatus::Pending | PaymentStatus::RequiresAction
            ) && attempt.action.is_none()
        }) {
            return Err(Error::InvalidState {
                reference: in_doubt.reference.clone(),
                status: if in_doubt.last_error.is_some() {
                    "awaiting the provider's confirmation".into()
                } else {
                    "being created".into()
                },
                operation: format!("followed by another attempt of {}", intent.reference),
            });
        }
        let reusable = attempts.into_iter().rev().find(|attempt| {
            matches!(
                attempt.status,
                PaymentStatus::Pending | PaymentStatus::RequiresAction
            ) && attempt.action.is_some()
                && gateway.is_none_or(|gateway| attempt.provider == gateway)
                && method.is_none_or(|method| {
                    attempt
                        .method
                        .as_ref()
                        .map_or("default", crate::method::PaymentMethod::kind)
                        == method
                })
        });
        Ok(reusable.map(|attempt| {
            let action =
                attempt
                    .action
                    .clone()
                    .unwrap_or(crate::checkout::CheckoutAction::AwaitApproval {
                        channel: String::new(),
                        qr_code: None,
                    });
            let mut started = started_from(attempt, action, true);
            started.intent = Some(intent.clone());
            started
        }))
    }

    /// Collect `request` through the gateways of `route` (default: the owner's `route` setting,
    /// else `EGYPAY_ROUTE`, else the default driver), primary first.
    ///
    /// A gateway is skipped when it is unavailable, and routing moves on after a failure only
    /// when the provider certainly holds nothing ([`Error::allows_failover`]). Any other failure
    /// (a timeout, a server error) stops routing and is returned: the attempt stays pending for
    /// reconciliation, and no second gateway is charged.
    ///
    /// With an idempotency key, a repeat returns the open attempt instead of starting another.
    ///
    /// # Errors
    ///
    /// The first non-failover error, or the last error when every gateway was skipped.
    pub async fn checkout_routed(
        &self,
        request: CheckoutRequest,
        route: Option<Route>,
    ) -> Result<StartedPayment> {
        Box::pin(self.checkout_routed_inner(request, route, None)).await
    }

    pub(crate) async fn checkout_routed_inner(
        &self,
        request: CheckoutRequest,
        route: Option<Route>,
        context: Option<crate::routing::RoutingContext>,
    ) -> Result<StartedPayment> {
        let owner = self.owner();
        let intent = self.open_intent(&owner, &request).await?;
        Self::require_open(&intent)?;
        if let Some(started) = self.reusable_attempt(&owner, &intent, None, None).await? {
            return Ok(started);
        }
        // An explicit route is 0.2 routing; without one, the scope's rules decide when it has any.
        if route.as_ref().is_none_or(Route::is_empty)
            && let Some(started) = self
                .checkout_by_rules(&owner, &intent, &request, context)
                .await?
        {
            return Ok(started);
        }
        let route = match route {
            Some(route) if !route.is_empty() => route,
            _ => match self.settings(&owner).await? {
                Some(settings) => settings.route(),
                None => {
                    let config = self.egypay().config();
                    if config.routing.route.is_empty() {
                        Route::primary(config.default.clone())
                    } else {
                        Route::new(config.routing.route.clone())
                    }
                }
            },
        };
        let mut template = Self::template(&intent)?;
        template.methods.clone_from(&request.methods);
        let mut skipped = Vec::new();
        let mut last_error = None;
        for gateway in route.gateways() {
            let mut attempt = template.clone();
            attempt.reference = new_reference();
            let reference = attempt.reference.clone();
            match self
                .start(&owner, gateway, attempt, Some(&intent), None, None)
                .await
            {
                Ok(mut started) => {
                    started.skipped = skipped;
                    started.intent = Some(intent);
                    return Ok(started);
                }
                Err(error) if error.allows_failover() => {
                    tracing::warn!(gateway, error = %error, "egypay routed past a gateway");
                    let stored = self.find(&reference).await?.is_some();
                    skipped.push(SkippedGateway {
                        gateway: gateway.clone(),
                        reason: error.to_string(),
                        reference: stored.then_some(reference),
                    });
                    last_error = Some(error);
                }
                Err(error) => return Err(error),
            }
        }
        Err(last_error.unwrap_or_else(|| Error::Unavailable {
            driver: "route".into(),
            reason: "the route names no gateway".into(),
        }))
    }

    /// Every gateway × method that could take `intent_reference` now, for a picker: from the
    /// owner's route plus every gateway with credentials for the owner, each method the gateway
    /// offers (and is enabled for), with its label, logo, surcharge, fees and limits. Options
    /// that are disabled, out of range or behind an open circuit are included with
    /// `available: false` and the reason; gateways without credentials are left out.
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`], settings and database errors.
    pub async fn options(&self, intent_reference: &str) -> Result<Vec<GatewayOption>> {
        let intent = self.intent_or_fail(intent_reference).await?;
        let owner = self.owner();
        if let Some(options) = Box::pin(self.options_by_rules(&owner, &intent)).await? {
            return Ok(options);
        }
        let mut names: Vec<String> = match self.settings(&owner).await? {
            Some(settings) => settings.route().gateways().to_vec(),
            None => self.egypay().config().routing.route.clone(),
        };
        for name in self.egypay().config().drivers.keys() {
            if !names.contains(name) {
                names.push(name.clone());
            }
        }
        let fees = self.egypay().fees();
        let mut options = Vec::new();
        for name in names {
            let Ok(driver) = self.driver_for(&owner, &name).await else {
                continue;
            };
            let config = driver.config();
            // A gateway without this owner's credentials isn't an option at all.
            if !driver.gateway().config_keys().missing(config).is_empty() {
                continue;
            }
            let allowed = config.methods();
            let is_allowed =
                |kind: &str| allowed.is_empty() || allowed.iter().any(|allowed| allowed == kind);
            // A provider that lists its own methods (with its own customer charges) for this
            // amount is asked; when it can't answer, the static method list stands.
            let listed = if driver.circuit_closed() {
                match driver
                    .gateway()
                    .provider_methods(config, &intent.amount)
                    .await
                {
                    Ok(listed) => listed,
                    Err(error) => {
                        tracing::warn!(gateway = %name, error = %error, "egypay provider method list failed");
                        Vec::new()
                    }
                }
            } else {
                Vec::new()
            };
            let rows: Vec<(String, Option<crate::gateway::ProviderMethod>)> = if listed.is_empty() {
                driver
                    .capabilities()
                    .methods
                    .into_iter()
                    .filter(|method| is_allowed(method))
                    .map(|method| (method.to_owned(), None))
                    .collect()
            } else {
                listed
                    .into_iter()
                    .filter(|listed| is_allowed(listed.method.kind()))
                    .map(|listed| (listed.method.kind().to_owned(), Some(listed)))
                    .collect()
            };
            for (method, listed) in rows {
                let method = method.as_str();
                let surcharge = surcharge(&fees, &name, &intent.amount, Some(method));
                let total = Money::new(
                    intent.amount.minor.saturating_add(surcharge.minor),
                    intent.amount.currency.clone(),
                );
                let check = availability(&driver, &total, &[method]).and_then(|()| {
                    if driver.circuit_closed() {
                        Ok(())
                    } else {
                        Err(Error::CircuitOpen {
                            driver: name.clone(),
                        })
                    }
                });
                let currency = intent.amount.currency.clone();
                // What the provider collects on top of the amount (its service charge, when the
                // customer pays it).
                let provider_charge = listed
                    .as_ref()
                    .filter(|listed| listed.total.currency == currency)
                    .map(|listed| {
                        Money::new(
                            (listed.total.minor - intent.amount.minor).max(0),
                            currency.clone(),
                        )
                    });
                options.push(GatewayOption {
                    gateway: name.clone(),
                    driver: config.driver.clone(),
                    label: config.label().to_owned(),
                    logo: config.logo().to_owned(),
                    method: method.to_owned(),
                    fees: fees.quote(&name, &total, Some(method), false),
                    total,
                    surcharge,
                    min: config
                        .min_minor()
                        .map(|minor| Money::new(minor, currency.clone())),
                    max: config
                        .max_minor()
                        .map(|minor| Money::new(minor, currency.clone())),
                    available: check.is_ok() && intent.is_open(),
                    reason: match check {
                        Err(error) => Some(error.to_string()),
                        Ok(()) if !intent.is_open() => {
                            Some(format!("the intent is {}", intent.status))
                        }
                        Ok(()) => None,
                    },
                    provider_method: listed.as_ref().map(|listed| listed.method.clone()),
                    provider_charge,
                    provider_label: listed.map(|listed| listed.label),
                    base_amount: None,
                    rate: None,
                    role: None,
                });
            }
        }
        Ok(options)
    }

    /// Run the customer's choice for `intent_reference`: an attempt on the chosen gateway with
    /// the chosen method (and the gateway's surcharge added). Choosing the same gateway and
    /// method again returns the open attempt instead of starting another.
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`], [`Error::InvalidState`] (paid or cancelled), availability, provider
    /// and database errors. No failover: the customer chose this gateway.
    pub async fn execute(
        &self,
        intent_reference: &str,
        selection: Selection,
    ) -> Result<StartedPayment> {
        let intent = self.intent_or_fail(intent_reference).await?;
        Self::require_open(&intent)?;
        let owner = self.owner();
        let method_kind = selection
            .method
            .as_ref()
            .map_or("default", crate::method::PaymentMethod::kind);
        if let Some(started) = self
            .reusable_attempt(&owner, &intent, Some(&selection.gateway), Some(method_kind))
            .await?
        {
            return Ok(started);
        }
        let mut request = Self::template(&intent)?;
        if let Some(method) = selection.method.clone() {
            request.methods = vec![method];
        }
        for (key, value) in selection.options {
            request.options.insert(key, value);
        }
        let chosen = selection
            .method
            .as_ref()
            .map(crate::method::PaymentMethod::kind);
        if let Some(started) = Box::pin(self.execute_by_rules(
            &owner,
            &intent,
            request.clone(),
            &selection.gateway,
            chosen,
        ))
        .await?
        {
            return Ok(started);
        }
        let fees = self.egypay().fees();
        let extra = surcharge(
            &fees,
            &selection.gateway,
            &intent.amount,
            selection
                .method
                .as_ref()
                .map(crate::method::PaymentMethod::kind),
        );
        if extra.minor > 0 {
            request.amount = Money::new(
                intent.amount.minor.saturating_add(extra.minor),
                intent.amount.currency.clone(),
            );
            request
                .metadata
                .insert("egypay_surcharge_minor".into(), extra.minor.into());
        }
        let mut started = self
            .start(
                &owner,
                &selection.gateway,
                request,
                Some(&intent),
                None,
                None,
            )
            .await?;
        started.intent = Some(intent);
        Ok(started)
    }
}
