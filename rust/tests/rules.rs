//! Routing rules on stored intents: the country decides the gateway and the currency, the rate is
//! locked on the intent, the picker and `execute` follow the decision, a locked central rule beats
//! a tenant's, and an intent opened before any rule existed is decided when it is next used.

// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(feature = "sqlite")]

mod common;

use egypay::drivers::fake::{FakeGateway, TEST_SECRET};
use egypay::routing::{RoutingContext, RuleSet, RulesSources, StaticRules};
use egypay::{CheckoutRequest, Error, Money, PaymentStatus, Payments, Scope, Selection};
use laravel::Application;
use serde_json::json;

/// `fake` takes Egyptian customers in EGP; `intl` (a fake that only takes USD) everyone else.
const RULES: &str = r#"{
  "version": "1",
  "rules": [
    { "id": "egypt", "kind": "route",
      "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
      "then": { "gateways": [ { "gateway": "fake" } ], "currency": "base" } },
    { "id": "world", "kind": "route", "priority": "-1",
      "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
      "then": { "gateways": [ { "gateway": "intl", "currency": "USD" } ], "country_sensitive": true } }
  ],
  "default": { "use": "settings_route" }
}"#;

fn app(extra: &[(&str, &str)]) -> Application {
    let mut env = vec![
        ("EGYPAY_DRIVERS", "intl"),
        ("EGYPAY_INTL_DRIVER", "fake"),
        ("EGYPAY_INTL_SECRET", TEST_SECRET),
        ("EGYPAY_INTL_CURRENCIES", "USD"),
        ("EGYPAY_FX_RATES", "USD:EGP=48.25"),
    ];
    env.extend_from_slice(extra);
    common::configure(&env).create()
}

fn rules_app() -> Application {
    app(&[("EGYPAY_ROUTING_RULES", RULES)])
}

async fn payments() -> Payments {
    Payments::current().await.unwrap()
}

fn order(minor: i64, country: Option<&str>) -> CheckoutRequest {
    let mut request = CheckoutRequest::new(Money::egp(minor));
    request.customer.country = country.map(str::to_owned);
    request
}

#[tokio::test]
async fn an_egyptian_customer_pays_the_local_gateway_in_egp() {
    rules_app()
        .scope(async || {
            let egypay = common::egypay().await;
            let (local, intl) = (egypay.fake("fake"), egypay.fake("intl"));
            let started = payments()
                .await
                .checkout_routed(order(1000_00, Some("EG")), None)
                .await
                .unwrap();
            assert_eq!(started.payment.provider, "fake");
            assert_eq!(started.payment.amount, Money::egp(1000_00));
            assert_eq!(started.payment.base_amount, None);
            assert_eq!(started.payment.routing_rule.as_deref(), Some("egypt"));
            let intent = started.intent.unwrap();
            assert_eq!(intent.country.as_deref(), Some("EG"));
            assert!(intent.rules_hash.is_some());
            local.assert_checkout_count(1);
            intl.assert_checkout_count(0);
        })
        .await;
    common::scenario("S-RULE-001");
}

#[tokio::test]
async fn a_foreign_customer_pays_in_usd_at_the_locked_rate() {
    rules_app()
        .scope(async || {
            let egypay = common::egypay().await;
            let (local, _intl) = (egypay.fake("fake"), egypay.fake("intl"));
            let payments = payments().await;
            let started = payments
                .checkout_routed(order(1000_00, Some("de")), None)
                .await
                .unwrap();
            let payment = started.payment;
            assert_eq!(payment.provider, "intl");
            // 1000.00 EGP at 48.25 EGP per USD is 20.7253… USD: 20.73, half-up to the cent.
            assert_eq!(payment.amount, Money::new(20_73, "USD".parse().unwrap()));
            assert_eq!(payment.base_amount, Some(Money::egp(1000_00)));
            assert!(payment.fx_quote_id.is_some());
            assert_eq!(payment.routing_rule.as_deref(), Some("world"));
            local.assert_checkout_count(0);

            // The USD amount settles it.
            let paid = egypay::webhook::handle(
                &payments,
                "intl",
                &FakeGateway::paid_webhook(&payment.reference, &payment.amount),
            )
            .await;
            assert_eq!(paid.status, 200);
            let settled = payments.find_or_fail(&payment.reference).await.unwrap();
            assert_eq!(settled.status, PaymentStatus::Paid);

            // Another foreign order, answered with the intent's EGP amount: a mismatch.
            let other = payments
                .checkout_routed(order(500_00, Some("FR")), None)
                .await
                .unwrap()
                .payment;
            egypay::webhook::handle(
                &payments,
                "intl",
                &FakeGateway::paid_webhook(&other.reference, &Money::egp(500_00)),
            )
            .await;
            let other = payments.find_or_fail(&other.reference).await.unwrap();
            assert_ne!(other.status, PaymentStatus::Paid);
        })
        .await;
    common::scenario("S-RULE-002");
}

#[tokio::test]
async fn the_rate_stays_locked_on_the_intent() {
    rules_app()
        .scope(async || {
            let egypay = common::egypay().await;
            egypay.fake("fake");
            egypay.fake("intl");
            let payments = payments().await;
            let mut request = order(1000_00, Some("US"));
            request.idempotency_key = Some("order-7".into());
            let intent = payments.create_intent(request).await.unwrap();
            let first = payments.options(&intent.reference).await.unwrap();
            let usd = first.iter().find(|o| o.gateway == "intl").unwrap();
            assert_eq!(usd.total.minor, 20_73);
            assert_eq!(usd.base_amount, Some(Money::egp(1000_00)));
            assert!(usd.rate.is_some());

            // The rate source moves; the intent keeps its quote.
            egypay.set_rates(egypay::fx::Rates::new(
                egypay::fx::StaticRates::parse("USD:EGP=50").unwrap(),
            ));
            let again = payments.options(&intent.reference).await.unwrap();
            let usd = again.iter().find(|o| o.gateway == "intl").unwrap();
            assert_eq!(usd.total.minor, 20_73);
            let decision = payments.decision(&intent.reference).await.unwrap().unwrap();
            assert_eq!(decision.route_rule.as_deref(), Some("world"));
            assert!(decision.candidate("intl").unwrap().quote.is_some());

            // A fresh intent gets the new rate.
            let other = payments
                .create_intent(order(1000_00, Some("US")))
                .await
                .unwrap();
            let fresh = payments.options(&other.reference).await.unwrap();
            assert_eq!(
                fresh
                    .iter()
                    .find(|o| o.gateway == "intl")
                    .unwrap()
                    .total
                    .minor,
                20_00
            );
        })
        .await;
    common::scenario("S-RULE-003");
}

#[tokio::test]
async fn an_unknown_country_takes_the_default_route() {
    rules_app()
        .scope(async || {
            let egypay = common::egypay().await;
            let (local, intl) = (egypay.fake("fake"), egypay.fake("intl"));
            let payments = payments().await;
            let started = payments
                .checkout_routed(order(1000_00, None), None)
                .await
                .unwrap();
            // Neither route matches a missing country: the default (the configured route).
            assert_eq!(started.payment.provider, "fake");
            assert_eq!(started.payment.routing_rule, None);
            local.assert_checkout_count(1);
            intl.assert_checkout_count(0);
            let intent = started.intent.unwrap();
            let decision = payments.decision(&intent.reference).await.unwrap().unwrap();
            assert!(decision.country.value.is_none());
            assert!(decision.steps.iter().all(|step| !step.matched));
        })
        .await;
    common::scenario("S-RULE-004");
}

#[tokio::test]
async fn execute_refuses_a_gateway_the_decision_does_not_offer() {
    let rules = r#"{ "version": "1", "rules": [
        { "id": "no-intl-for-egypt", "kind": "constrain",
          "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
          "then": { "deny": ["intl"] } } ] }"#;
    app(&[("EGYPAY_ROUTING_RULES", rules)])
        .scope(async || {
            let egypay = common::egypay().await;
            egypay.fake("fake");
            let intl = egypay.fake("intl");
            let payments = payments().await;
            let intent = payments
                .create_intent(order(100_00, Some("EG")))
                .await
                .unwrap();
            let error = payments
                .execute(&intent.reference, Selection::new("intl"))
                .await
                .unwrap_err();
            assert!(matches!(error, Error::NotAllowed { .. }), "{error:?}");
            assert_eq!(error.webhook_status(), 403);
            intl.assert_checkout_count(0);
            // The picker shows it as unavailable, with the rule.
            let options = payments.options(&intent.reference).await.unwrap();
            let denied = options.iter().find(|o| o.gateway == "intl").unwrap();
            assert!(!denied.available);
            assert_eq!(
                denied.reason.as_deref(),
                Some("denied_by:no-intl-for-egypt")
            );
            let started = payments
                .execute(&intent.reference, Selection::new("fake"))
                .await
                .unwrap();
            assert_eq!(started.payment.provider, "fake");
        })
        .await;
    common::scenario("S-RULE-005");
}

#[tokio::test]
async fn a_locked_central_rule_beats_the_tenants() {
    app(&[])
        .scope(async || {
            let egypay = common::egypay().await;
            let (local, intl) = (egypay.fake("fake"), egypay.fake("intl"));
            let central: RuleSet = serde_json::from_value(json!({
                "version": "1",
                "rules": [
                    { "id": "sanctions", "kind": "constrain", "locked": true,
                      "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "US" } ] },
                      "then": { "deny": ["intl"] } },
                    { "id": "world", "kind": "route",
                      "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
                      "then": { "gateways": [ { "gateway": "fake" } ] } }
                ]
            }))
            .unwrap();
            // The tenant replaces both: the unlocked route is theirs, the locked rule stays.
            let tenant: RuleSet = serde_json::from_value(json!({
                "version": "1",
                "rules": [
                    { "id": "sanctions", "enabled": false },
                    { "id": "world", "kind": "route",
                      "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
                      "then": { "gateways": [ { "gateway": "intl", "currency": "USD" },
                                              { "gateway": "fake" } ] } }
                ]
            }))
            .unwrap();
            egypay.set_rules_sources(
                RulesSources::new().with(StaticRules::new().central(central).tenant("7", tenant)),
            );
            // The tenant's own merchant accounts.
            egypay.resolve_credentials_with(egypay::credentials::from_fn(
                |_owner, name: String, base: egypay::EgypayConfig| async move {
                    Ok(base.driver(&name).credential("secret", TEST_SECRET))
                },
            ));
            let payments = payments().await.scope(Scope::tenant(7));

            // A German customer follows the tenant's route.
            let german = payments
                .checkout_routed(order(500_00, Some("DE")), None)
                .await
                .unwrap();
            assert_eq!(german.payment.provider, "intl");
            assert_eq!(german.payment.amount.currency.code(), "USD");

            // An American one can't use intl: the locked central constraint still applies.
            let american = payments
                .checkout_routed(order(500_00, Some("US")), None)
                .await
                .unwrap();
            assert_eq!(american.payment.provider, "fake");
            let decision = payments
                .decision(&american.intent.unwrap().reference)
                .await
                .unwrap()
                .unwrap();
            assert_eq!(decision.constraints, ["sanctions"]);
            assert!(
                decision
                    .dropped
                    .iter()
                    .any(|c| c.gateway == "intl" && c.reason.as_deref() == Some("denied_by:sanctions"))
            );
            intl.assert_checkout_count(1);
            local.assert_checkout_count(1);
            // Validation tells the tenant its switch-off was ignored.
            let report = payments.validate_routing_rules().await.unwrap();
            assert!(
                report
                    .warnings
                    .iter()
                    .any(|w| w.code == "locked_override_ignored"
                        && w.rule.as_deref() == Some("sanctions")),
                "{report:?}"
            );
        })
        .await;
    common::scenario("S-RULE-006");
}

#[tokio::test]
async fn an_intent_opened_before_any_rule_is_decided_when_used() {
    app(&[])
        .scope(async || {
            let egypay = common::egypay().await;
            egypay.fake("fake");
            egypay.fake("intl");
            let payments = payments().await;
            let intent = payments
                .create_intent(order(1000_00, Some("FR")))
                .await
                .unwrap();
            assert!(intent.rules_hash.is_none());
            assert!(
                payments
                    .decision(&intent.reference)
                    .await
                    .unwrap()
                    .is_none()
            );

            // Rules arrive; the open intent is decided the next time it is used.
            egypay.set_rules_sources(
                RulesSources::new()
                    .with(StaticRules::new().central(RuleSet::from_json(RULES).unwrap())),
            );
            let options = payments.options(&intent.reference).await.unwrap();
            assert!(options.iter().any(|o| o.gateway == "intl" && o.available));
            let stored = payments.intent(&intent.reference).await.unwrap().unwrap();
            assert_eq!(stored.country.as_deref(), Some("FR"));
            assert!(stored.rules_hash.is_some());
            let started = payments
                .execute(&intent.reference, Selection::new("intl"))
                .await
                .unwrap();
            assert_eq!(
                started.payment.amount,
                Money::new(20_73, "USD".parse().unwrap())
            );
        })
        .await;
    common::scenario("S-RULE-007");
}

#[tokio::test]
async fn simulate_explains_without_storing() {
    rules_app()
        .scope(async || {
            let egypay = common::egypay().await;
            egypay.fake("fake");
            egypay.fake("intl");
            let payments = payments().await;
            let context = RoutingContext::new(Money::egp(1000_00)).country("SA");
            let decision = payments.simulate(&context).await.unwrap();
            assert_eq!(decision.route_rule.as_deref(), Some("world"));
            let candidate = decision.candidate("intl").unwrap();
            assert_eq!(
                candidate.amount,
                Some(Money::new(20_73, "USD".parse().unwrap()))
            );
            assert!(candidate.quote.is_none());
            assert_eq!(decision.trace()["route"]["rule"], "world");
        })
        .await;
    common::scenario("S-RULE-008");
}

#[tokio::test]
async fn unreadable_configured_rules_fail_closed() {
    app(&[("EGYPAY_ROUTING_RULES", "{ not json")])
        .scope(async || {
            let egypay = common::egypay().await;
            let local = egypay.fake("fake");
            let error = payments()
                .await
                .checkout_routed(order(100_00, Some("EG")), None)
                .await
                .unwrap_err();
            assert!(matches!(error, Error::Config(_)), "{error:?}");
            local.assert_checkout_count(0);
        })
        .await;
    common::scenario("S-RULE-009");
}

#[tokio::test]
async fn a_base_currency_refund_takes_the_proportional_share() {
    rules_app()
        .scope(async || {
            let egypay = common::egypay().await;
            egypay.fake("fake");
            egypay.fake("intl");
            let payments = payments().await;
            let started = payments
                .checkout_routed(order(1000_00, Some("GB")), None)
                .await
                .unwrap();
            let payment = started.payment;
            egypay::webhook::handle(
                &payments,
                "intl",
                &FakeGateway::paid_webhook(&payment.reference, &payment.amount),
            )
            .await;
            // A third of the order (333.33 EGP) is 6.91 USD of 20.73; the rest takes 13.82.
            let first = payments
                .refund_in_base(
                    &payment.reference,
                    Money::egp(333_33),
                    egypay::RefundRequest::new(Money::egp(0)),
                )
                .await
                .unwrap();
            assert_eq!(first.amount_minor, 6_91);
            assert_eq!(first.currency, "USD");
            assert_eq!(first.base_amount_minor, Some(333_33));
            let rest = payments
                .refund_in_base(
                    &payment.reference,
                    Money::egp(666_67),
                    egypay::RefundRequest::new(Money::egp(0)),
                )
                .await
                .unwrap();
            assert_eq!(rest.amount_minor, 13_82);
        })
        .await;
    common::scenario("S-RULE-010");
}

#[tokio::test]
async fn routing_commands_simulate_validate_and_export() {
    let app = rules_app();
    app.scope(async || {
        common::fake().await;
        use laravel::testing::prelude::*;
        app.command("egypay:routing:simulate --amount 1000.00 --country DE")
            .await
            .assert_successful()
            .assert_output_contains("rule world")
            .assert_output_contains("intl")
            .assert_output_contains("20.73 USD");
        app.command("egypay:routing:simulate --amount 1000.00 --country EG --json")
            .await
            .assert_successful()
            .assert_output_contains("\"route_rule\": \"egypt\"");
        app.command("egypay:routing:validate")
            .await
            .assert_successful()
            .assert_output_contains("central: ok");
        app.command("egypay:routing:export")
            .await
            .assert_successful()
            .assert_output_contains("current-route")
            .assert_output_contains("listed_then_configured");
    })
    .await;

    // A rule naming a gateway that doesn't exist fails validation.
    let broken = r#"{"version": "1", "rules": [{"id": "x", "kind": "route",
        "then": {"gateways": [{"gateway": "nowhere"}]}}]}"#;
    let app = app_with(&[("EGYPAY_ROUTING_RULES", broken)]);
    app.scope(async || {
        common::fake().await;
        use laravel::testing::prelude::*;
        app.command("egypay:routing:validate")
            .await
            .assert_failed()
            .assert_error_output_contains("unknown_gateway");
    })
    .await;
    common::scenario("S-RULE-011");
}

fn app_with(extra: &[(&str, &str)]) -> Application {
    app(extra)
}

#[tokio::test]
async fn the_routing_admin_routes_are_opt_in_and_gated() {
    use laravel::testing::prelude::*;

    // Off by default.
    let closed = rules_app();
    closed
        .scope(async || {
            closed
                .post("/egypay/routing/simulate")
                .json(json!({"amount": {"minor": "100000", "currency": "EGP"}}))
                .await
                .assert_status(404);
        })
        .await;

    let app = app(&[
        ("EGYPAY_ROUTING_RULES", RULES),
        ("EGYPAY_ROUTING_ADMIN_ROUTES", "true"),
        ("EGYPAY_ROUTING_RULES_TABLE", "true"),
    ]);
    app.scope(async || {
        common::fake().await;
        let context = json!({"amount": {"minor": "100000", "currency": "EGP"},
            "country_signals": {"explicit": "DE"}});
        // On, but no gate: refused.
        app.post("/egypay/routing/simulate")
            .json(context.clone())
            .await
            .assert_status(403);

        common::egypay()
            .await
            .set_routing_admin_gate(|request: egypay::routing_admin::AdminRequest| async move {
                (request.header("x-admin") == Some("yes")).then(|| "ops".to_owned())
            });
        app.post("/egypay/routing/simulate")
            .json(context.clone())
            .await
            .assert_status(403);
        let response = app
            .post("/egypay/routing/simulate")
            .header("x-admin", "yes")
            .json(context.clone())
            .await;
        response.assert_status(200);
        let decision: serde_json::Value = response.json();
        assert_eq!(decision["route_rule"], "world");
        assert_eq!(decision["candidates"][0]["gateway"], "intl");

        let rules: serde_json::Value = app
            .get("/egypay/routing/rules")
            .header("x-admin", "yes")
            .await
            .json();
        assert_eq!(rules["rules"].as_array().unwrap().len(), 2);

        // A rule with errors is refused and not stored.
        let response = app
            .put("/egypay/routing/rules/promo")
            .header("x-admin", "yes")
            .json(json!({"kind": "route", "then": {"gateways": [{"gateway": "nowhere"}]}}))
            .await;
        response.assert_status(422);
        let report: serde_json::Value = response.json();
        assert_eq!(report["errors"][0]["code"], "unknown_gateway");

        // A good one is stored, with the gate's actor, and routes from then on.
        app.put("/egypay/routing/rules/vip")
            .header("x-admin", "yes")
            .json(json!({"kind": "route", "priority": "10",
                "when": {"all": [{"attr": "customer.groups", "op": "intersects", "values": ["vip"]}]},
                "then": {"gateways": [{"gateway": "fake"}]}}))
            .await
            .assert_status(200);
        let actor: Option<String> = laravel::db::table("payment_routing_rules")
            .filter(laravel::db::col("rule_id").eq("vip".to_owned()))
            .value("updated_by")
            .await
            .unwrap();
        assert_eq!(actor.as_deref(), Some("ops"));
        let vip = payments()
            .await
            .simulate(
                &RoutingContext::new(Money::egp(100_000))
                    .country("DE")
                    .group("vip"),
            )
            .await
            .unwrap();
        assert_eq!(vip.route_rule.as_deref(), Some("vip"));

        app.post("/egypay/routing/validate")
            .header("x-admin", "yes")
            .await
            .assert_status(200);
    })
    .await;
    common::scenario("S-RULE-012");
}
