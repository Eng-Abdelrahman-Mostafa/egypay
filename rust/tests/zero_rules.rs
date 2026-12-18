//! With no routing rules, routed checkout, the picker and `execute` behave exactly as in 0.2.
//!
//! The expected output in `tests/fixtures/zero_rules_0_2.json` was recorded by running this test
//! on the 0.2 routing code, before the rules engine existed (`EGYPAY_PIN_WRITE=1`); it pins the
//! routed order, the picker rows
//! (unavailable ones with their reasons), `execute` on any configured gateway, and a non-EGP
//! amount through gateways without a currency list.

// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(feature = "sqlite")]

mod common;

use egypay::drivers::fake::TEST_SECRET;
use egypay::fees::{FeeRule, FeeSchedule};
use egypay::{
    CheckoutRequest, Currency, Error, GatewayOption, Money, PaymentMethod, Payments, Selection,
    StartedPayment,
};
use serde_json::{Value, json};

const PIN: &str = "tests/fixtures/zero_rules_0_2.json";

fn option_json(option: &GatewayOption) -> Value {
    json!({
        "gateway": option.gateway,
        "driver": option.driver,
        "label": option.label,
        "logo": option.logo,
        "method": option.method,
        "total": option.total,
        "surcharge": option.surcharge,
        "fees": option.fees,
        "min": option.min,
        "max": option.max,
        "available": option.available,
        "reason": option.reason,
        "provider_method": option.provider_method,
        "provider_charge": option.provider_charge,
        "provider_label": option.provider_label,
    })
}

fn started_json(started: &egypay::Result<StartedPayment>) -> Value {
    match started {
        Ok(started) => json!({
            "provider": started.payment.provider,
            "amount": started.payment.amount,
            "method": started.payment.method,
            "replayed": started.replayed,
            "skipped": started
                .skipped
                .iter()
                .map(|skipped| json!({"gateway": skipped.gateway, "reason": skipped.reason, "stored": skipped.reference.is_some()}))
                .collect::<Vec<_>>(),
        }),
        Err(error) => json!({ "error": error.to_string() }),
    }
}

/// The 0.2 routed checkout: the route from the settings, no rules.
async fn routed(payments: &Payments, request: CheckoutRequest) -> egypay::Result<StartedPayment> {
    payments.checkout_routed(request, None).await
}

#[tokio::test]
async fn zero_rules_reproduce_0_2() {
    let app = common::configure(&[
        ("EGYPAY_DRIVERS", "backup,spare,extra"),
        ("EGYPAY_BACKUP_DRIVER", "fake"),
        ("EGYPAY_BACKUP_SECRET", TEST_SECRET),
        ("EGYPAY_BACKUP_LABEL", "Backup cards"),
        ("EGYPAY_BACKUP_MAX_MINOR", "30000"),
        ("EGYPAY_SPARE_DRIVER", "fake"),
        ("EGYPAY_SPARE_SECRET", TEST_SECRET),
        ("EGYPAY_SPARE_ENABLED", "false"),
        ("EGYPAY_EXTRA_DRIVER", "fake"),
        ("EGYPAY_EXTRA_SECRET", TEST_SECRET),
        ("EGYPAY_EXTRA_METHODS", "card"),
        ("EGYPAY_ROUTE", "fake,backup"),
    ])
    .create();
    app.scope(async || {
        let egypay = common::egypay().await;
        let primary = egypay.fake("fake");
        for name in ["backup", "spare", "extra"] {
            egypay.fake(name);
        }
        egypay.set_fees(
            FeeSchedule::new()
                .surcharge(FeeRule::fixed(5_00).provider("backup").method("card"))
                .gateway(FeeRule::percent_bps(200).named("card processing")),
        );
        let payments = Payments::current().await.unwrap();
        let mut record = serde_json::Map::new();

        for (name, minor) in [("picker_200", 200_00), ("picker_500", 500_00)] {
            let intent = payments
                .create_intent(CheckoutRequest::new(Money::egp(minor)))
                .await
                .unwrap();
            let options = payments.options(&intent.reference).await.unwrap();
            record.insert(
                name.into(),
                options.iter().map(option_json).collect::<Vec<_>>().into(),
            );
        }

        let usd = Money::new(10_00, Currency::USD);
        let intent = payments
            .create_intent(CheckoutRequest::new(usd.clone()))
            .await
            .unwrap();
        record.insert(
            "picker_usd".into(),
            payments
                .options(&intent.reference)
                .await
                .unwrap()
                .iter()
                .map(option_json)
                .collect::<Vec<_>>()
                .into(),
        );

        record.insert(
            "routed".into(),
            started_json(&routed(&payments, CheckoutRequest::new(Money::egp(100_00))).await),
        );
        record.insert(
            "routed_usd".into(),
            started_json(&routed(&payments, CheckoutRequest::new(usd)).await),
        );
        primary.fail_checkouts(Error::connection_refused("fake"));
        record.insert(
            "routed_failover".into(),
            started_json(&routed(&payments, CheckoutRequest::new(Money::egp(120_00))).await),
        );
        record.insert(
            "routed_over_max".into(),
            started_json(&routed(&payments, CheckoutRequest::new(Money::egp(400_00))).await),
        );

        let mut executed = Vec::new();
        for selection in [
            Selection::new("backup").method(PaymentMethod::Card),
            Selection::new("extra"),
            Selection::new("extra").method(PaymentMethod::Card),
            Selection::new("spare"),
            Selection::new("paymob"),
            Selection::new("nope"),
        ] {
            let intent = payments
                .create_intent(CheckoutRequest::new(Money::egp(200_00)))
                .await
                .unwrap();
            executed.push(started_json(
                &payments.execute(&intent.reference, selection).await,
            ));
        }
        record.insert("execute".into(), executed.into());

        let actual = Value::Object(record);
        let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join(PIN);
        if std::env::var("EGYPAY_PIN_WRITE").is_ok_and(|value| value == "1") {
            std::fs::write(&path, serde_json::to_string_pretty(&actual).unwrap() + "\n").unwrap();
        }
        let expected: Value =
            serde_json::from_str(&std::fs::read_to_string(&path).expect("the 0.2 pin")).unwrap();
        assert_eq!(
            actual,
            expected,
            "zero rules must behave as 0.2:\n{}",
            serde_json::to_string_pretty(&actual).unwrap()
        );
    })
    .await;
    common::scenario("S-RULE-013");
}
