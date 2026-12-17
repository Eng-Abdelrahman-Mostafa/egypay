//! Every real driver against the documented fixtures: checkout, inquiry, refund, void and
//! cancel through the HTTP fake (stray requests fail), and webhooks signed the way each provider
//! signs them.

// The test application runs on SQLite in memory (`tests/common`).
#![cfg(feature = "sqlite")]

use egypay::drivers::{
    fawaterak::Fawaterak, fawry::Fawry, geidea::Geidea, kashier::Kashier, myfatoorah::MyFatoorah,
    opay::OPay, paymob::Paymob, paymob::PaymobLegacy, paysky::PaySky, paytabs::PayTabs, xpay::XPay,
};
use egypay::testing::{self, fake_provider, fixture, signed_webhook, test_config};
use egypay::{
    CheckoutAction, CheckoutRequest, Customer, DriverConfig, Error, Gateway, IncomingRequest,
    Money, OperationStatus, PaymentMethod, PaymentRef, PaymentStatus, RefundRequest, WebhookKind,
};
use laravel::Application;

const REFERENCE: &str = "pay_fixture";

fn app() -> Application {
    Application::configure()
        .for_testing(env!("CARGO_MANIFEST_DIR"))
        .with_envs([
            ("DB_CONNECTION", "sqlite"),
            ("DATABASE_URL", "sqlite::memory:"),
            ("CACHE_STORE", "memory"),
            ("QUEUE_CONNECTION", "sync"),
            ("SESSION_DRIVER", "memory"),
        ])
        .create()
}

fn request() -> CheckoutRequest {
    CheckoutRequest::new(Money::egp(10_000))
        .reference(REFERENCE)
        .customer(Customer::new(
            "Test",
            "Customer",
            "customer@example.com",
            "01234567891",
        ))
        .return_url("https://shop.test/egypay/return/x")
        .webhook_url("https://shop.test/egypay/webhooks/x")
}

fn payment() -> PaymentRef {
    PaymentRef::new(REFERENCE, Money::egp(10_000))
}

/// The provider's paid webhook fixture, signed with the config's secret.
fn signed(config: &DriverConfig, name: &str) -> IncomingRequest {
    let payload = fixture(&format!("{name}/webhook_paid.json")).expect("webhook fixture");
    signed_webhook(config, &payload).expect("signed webhook")
}

/// The same request with `from` replaced by `to` in its body (the signature left as it was).
fn tampered(request: &IncomingRequest, from: &str, to: &str) -> IncomingRequest {
    let body = String::from_utf8(request.body.clone()).unwrap();
    assert!(body.contains(from), "`{from}` is not in {body}");
    let mut copy = request.clone();
    copy.body = body.replace(from, to).into_bytes();
    copy
}

/// The fixture body with no signature at all.
fn unsigned(name: &str) -> IncomingRequest {
    let payload = fixture(&format!("{name}/webhook_paid.json")).unwrap();
    IncomingRequest::post(payload.to_string().into_bytes())
        .header("content-type", "application/json")
}

/// Verify the paid fixture, then that tampering and stripping the signature are refused.
fn assert_webhook(
    gateway: &dyn Gateway,
    config: &DriverConfig,
    name: &str,
    amount: Option<Money>,
    tamper: (&str, &str),
) {
    let request = signed(config, name);
    let event = gateway.parse_webhook(config, &request).unwrap();
    assert_eq!(event.status, PaymentStatus::Paid, "{name}");
    assert_eq!(event.kind, WebhookKind::Payment, "{name}");
    assert_eq!(event.amount, amount, "{name}");
    assert!(!event.event_key.is_empty(), "{name}");

    let forged = tampered(&request, tamper.0, tamper.1);
    assert!(
        matches!(
            gateway.parse_webhook(config, &forged),
            Err(Error::InvalidSignature { .. })
        ),
        "{name}: a tampered webhook must be refused"
    );
    assert!(
        matches!(
            gateway.parse_webhook(config, &unsigned(name)),
            Err(Error::MissingSignature { .. })
        ),
        "{name}: an unsigned webhook must be refused"
    );
}

fn assert_all_sent_to(http: &laravel::http::client::HttpFake, host: &str) {
    for request in http.sent() {
        assert!(
            request.url().starts_with(host),
            "unexpected request to {}",
            request.url()
        );
    }
}

#[test]
fn every_fixture_parses_and_every_driver_has_a_webhook_fixture() {
    for (path, _, body) in testing::FIXTURES {
        assert!(
            serde_json::from_str::<serde_json::Value>(body).is_ok(),
            "{path} is not JSON"
        );
    }
    for name in [
        "paymob",
        "fawry",
        "kashier",
        "geidea",
        "paysky",
        "opay",
        "fawaterak",
        "paytabs",
        "xpay",
        "myfatoorah",
    ] {
        assert!(
            fixture(&format!("{name}/webhook_paid.json")).is_some(),
            "{name}"
        );
    }
}

#[tokio::test]
async fn paymob_intention_inquiry_refund_void_and_webhook() {
    app()
        .scope(async || {
            let http = fake_provider("paymob");
            let config = test_config("paymob");

            let checkout = Paymob.checkout(&config, &request()).await.unwrap();
            assert_eq!(checkout.provider_reference.as_deref(), Some("217503754"));
            match &checkout.action {
                CheckoutAction::HostedSession {
                    session_id, url, ..
                } => {
                    assert_eq!(session_id, "egy_csk_test_3a1b2c3d4e5f60718293a4b5c6d7e8f9");
                    assert!(
                        url.starts_with("https://accept.paymob.com/unifiedcheckout/?publicKey=")
                    );
                }
                other => panic!("unexpected action {other:?}"),
            }

            let inquiry = Paymob
                .inquire(&config, &payment().provider_reference("217503754"))
                .await
                .unwrap();
            assert_eq!(inquiry.status, PaymentStatus::Paid);
            assert_eq!(inquiry.amount, Some(Money::egp(10_000)));
            assert_eq!(inquiry.transaction_id.as_deref(), Some("192036465"));
            assert_eq!(inquiry.provider_reference.as_deref(), Some("217503754"));
            assert_eq!(inquiry.method, Some(PaymentMethod::Card));

            let paid = payment().transaction_id("192036465");
            let refund = Paymob
                .refund(&config, &paid, &RefundRequest::new(Money::egp(2_500)))
                .await
                .unwrap();
            assert_eq!(refund.status, OperationStatus::Succeeded);
            assert_eq!(refund.provider_id.as_deref(), Some("192036999"));
            let void = Paymob.void(&config, &paid).await.unwrap();
            assert_eq!(void.status, OperationStatus::Succeeded);

            http.assert_sent(|r| r.url().ends_with("/v1/intention/"));
            http.assert_sent(|r| r.url().ends_with("/api/acceptance/void_refund/refund"));
            assert_all_sent_to(&http, "https://accept.paymob.com/");

            assert_webhook(
                &Paymob,
                &config,
                "paymob",
                Some(Money::egp(10_000)),
                ("\"success\":true", "\"success\":false"),
            );
        })
        .await;
}

#[tokio::test]
async fn paymob_legacy_iframe_wallet_and_kiosk() {
    app()
        .scope(async || {
            let http = fake_provider("paymob_legacy");
            let config = test_config("paymob_legacy")
                .option("integration_ids", "card=4097558,wallet=4097559,kiosk=4097560")
                .option("iframe_id", "830123");

            let card = PaymobLegacy
                .checkout(&config, &request().method(PaymentMethod::Card))
                .await
                .unwrap();
            assert_eq!(card.provider_reference.as_deref(), Some("217503754"));
            assert!(matches!(
                &card.action,
                CheckoutAction::Iframe { url } if url.contains("/api/acceptance/iframes/830123?payment_token=")
            ));

            let wallet = PaymobLegacy
                .checkout(
                    &config,
                    &request().method(PaymentMethod::Wallet {
                        provider: egypay::WalletProvider::Any,
                    }),
                )
                .await
                .unwrap();
            assert_eq!(wallet.status, PaymentStatus::RequiresAction);
            assert!(matches!(&wallet.action, CheckoutAction::Redirect { url } if url.contains("/wallet/")));

            let kiosk = PaymobLegacy
                .checkout(&config, &request().method(PaymentMethod::FawryReference))
                .await
                .unwrap();
            assert!(matches!(
                &kiosk.action,
                CheckoutAction::ReferenceCode { code, .. } if code == "9876543"
            ));

            let inquiry = PaymobLegacy.inquire(&config, &payment()).await.unwrap();
            assert_eq!(inquiry.status, PaymentStatus::Paid);
            let paid = payment().transaction_id("192036465");
            let refund = PaymobLegacy
                .refund(&config, &paid, &RefundRequest::new(Money::egp(2_500)))
                .await
                .unwrap();
            assert_eq!(refund.status, OperationStatus::Succeeded);
            assert_all_sent_to(&http, "https://accept.paymob.com/");
            assert_webhook(
                &PaymobLegacy,
                &config,
                "paymob",
                Some(Money::egp(10_000)),
                ("\"amount_cents\":10000", "\"amount_cents\":1"),
            );
        })
        .await;
}

#[tokio::test]
async fn fawry_reference_hosted_status_refund_cancel_and_webhook() {
    app()
        .scope(async || {
            let http = fake_provider("fawry");
            let config = test_config("fawry");

            let code = Fawry
                .checkout(&config, &request().method(PaymentMethod::FawryReference))
                .await
                .unwrap();
            assert!(matches!(
                &code.action,
                CheckoutAction::ReferenceCode { code, network, .. } if code == "963455678" && network == "fawry"
            ));
            assert_eq!(code.provider_reference.as_deref(), Some("963455678"));

            let hosted = Fawry
                .checkout(&config, &request().method(PaymentMethod::Card))
                .await
                .unwrap();
            assert_eq!(
                hosted.provider_reference.as_deref(),
                Some("5f1c2a3b4d5e6f7a8b9c0d1e")
            );
            assert!(matches!(&hosted.action, CheckoutAction::Redirect { url } if url.contains("payment-id=")));

            let inquiry = Fawry.inquire(&config, &payment()).await.unwrap();
            assert_eq!(inquiry.status, PaymentStatus::Paid);
            assert_eq!(inquiry.amount, Some(Money::egp(10_000)));
            assert_eq!(inquiry.provider_reference.as_deref(), Some("963455678"));
            assert_eq!(inquiry.method, Some(PaymentMethod::FawryReference));

            let paid = payment().transaction_id("963455678");
            let refund = Fawry
                .refund(&config, &paid, &RefundRequest::new(Money::egp(2_500)))
                .await
                .unwrap();
            assert_eq!(refund.status, OperationStatus::Succeeded);
            let cancel = Fawry.cancel(&config, &paid).await.unwrap();
            assert_eq!(cancel.status, OperationStatus::Succeeded);
            http.assert_sent(|r| r.url().contains("/status/v2?"));
            assert_all_sent_to(&http, "https://atfawry.fawrystaging.com/");

            assert_webhook(
                &Fawry,
                &config,
                "fawry",
                Some(Money::egp(10_000)),
                ("\"orderStatus\":\"PAID\"", "\"orderStatus\":\"REFUNDED\""),
            );
        })
        .await;
}

#[tokio::test]
async fn kashier_session_inquiry_refund_void_and_webhook() {
    app()
        .scope(async || {
            let http = fake_provider("kashier");
            let config = test_config("kashier");

            let checkout = Kashier.checkout(&config, &request()).await.unwrap();
            assert_eq!(
                checkout.provider_reference.as_deref(),
                Some("65f1c2a3b4d5e6f7a8b9c0d1")
            );
            assert!(matches!(
                &checkout.action,
                CheckoutAction::HostedSession { url, .. } if url.starts_with("https://payments.kashier.io/session/")
            ));

            let inquiry = Kashier
                .inquire(
                    &config,
                    &payment().provider_reference("65f1c2a3b4d5e6f7a8b9c0d1"),
                )
                .await
                .unwrap();
            assert_eq!(inquiry.status, PaymentStatus::Paid);
            assert_eq!(inquiry.amount, Some(Money::egp(10_000)));
            // The documented session payment has Kashier's order id but no transaction id.
            let order = "9ad06b17-755b-4e21-9774-aff3e2726ac9";
            assert_eq!(inquiry.transaction_id.as_deref(), Some(order));

            // Without a transaction id Kashier refunds the order's pay transaction.
            let refund = Kashier
                .refund(
                    &config,
                    &payment().transaction_id(order),
                    &RefundRequest::new(Money::egp(2_500)),
                )
                .await
                .unwrap();
            assert_eq!(refund.status, OperationStatus::Succeeded);
            assert_eq!(refund.provider_id.as_deref(), Some("TX-249894000"));
            http.assert_sent(|r| {
                r.json::<serde_json::Value>().is_ok_and(|body| {
                    body["apiOperation"] == "REFUND"
                        && body["transaction"]["amount"] == serde_json::json!(25.0)
                        && body["transaction"].get("targetTransactionId").is_none()
                })
            });
            // A webhook's `order:transaction` id targets that transaction.
            let paid = payment().transaction_id(format!("{order}:TX-249893963"));
            let void = Kashier.void(&config, &paid).await.unwrap();
            assert_eq!(void.status, OperationStatus::Succeeded);
            http.assert_sent(|r| {
                r.json::<serde_json::Value>().is_ok_and(|body| {
                    body["apiOperation"] == "VOID"
                        && body["transaction"]["targetTransactionId"] == "TX-249893963"
                })
            });
            http.assert_sent(|r| {
                r.url()
                    .ends_with("/v3/orders/9ad06b17-755b-4e21-9774-aff3e2726ac9")
            });
            for request in http.sent() {
                assert!(
                    request.url().starts_with("https://test-api.kashier.io/")
                        || request.url().starts_with("https://test-fep.kashier.io/"),
                    "unexpected request to {}",
                    request.url()
                );
            }

            assert_webhook(
                &Kashier,
                &config,
                "kashier",
                Some(Money::egp(10_000)),
                ("\"status\":\"SUCCESS\"", "\"status\":\"FAILURE\""),
            );
        })
        .await;
}

#[tokio::test]
async fn geidea_session_order_refund_void_cancel_and_webhook() {
    app()
        .scope(async || {
            let http = fake_provider("geidea");
            let config = test_config("geidea");

            let checkout = Geidea.checkout(&config, &request()).await.unwrap();
            assert_eq!(
                checkout.provider_reference.as_deref(),
                Some("b4c0a1d2-3e4f-4a5b-8c6d-7e8f9a0b1c2d")
            );
            assert!(matches!(
                &checkout.action,
                CheckoutAction::HostedSession { .. }
            ));

            let order = "8a3c2b1e-4d5f-4a6b-9c7d-0e1f2a3b4c5d";
            let paid = payment().transaction_id(order);
            let inquiry = Geidea.inquire(&config, &paid).await.unwrap();
            assert_eq!(inquiry.status, PaymentStatus::Paid);
            assert_eq!(inquiry.amount, Some(Money::egp(10_000)));
            assert_eq!(inquiry.refunded, None);
            assert_eq!(inquiry.method, Some(PaymentMethod::Card));

            for result in [
                Geidea
                    .refund(&config, &paid, &RefundRequest::new(Money::egp(2_500)))
                    .await
                    .unwrap(),
                Geidea.void(&config, &paid).await.unwrap(),
                Geidea.cancel(&config, &paid).await.unwrap(),
            ] {
                assert_eq!(result.status, OperationStatus::Succeeded);
                assert_eq!(result.provider_id.as_deref(), Some(order));
            }
            http.assert_sent_count(5);
            assert_all_sent_to(&http, "https://api.merchant.geidea.net/");

            assert_webhook(
                &Geidea,
                &config,
                "geidea",
                Some(Money::egp(10_000)),
                ("\"status\":\"Success\"", "\"status\":\"Failed\""),
            );
        })
        .await;
}

#[tokio::test]
async fn paysky_lightbox_inquiry_and_notification() {
    app()
        .scope(async || {
            let http = fake_provider("paysky");
            let config = test_config("paysky")
                .option("merchant_id", "45374")
                .option("terminal_id", "84949616");

            let checkout = PaySky.checkout(&config, &request()).await.unwrap();
            assert!(matches!(
                &checkout.action,
                CheckoutAction::Lightbox { params, .. } if params["MerchantReference"] == REFERENCE
            ));
            // The lightbox needs no server call.
            http.assert_nothing_sent();

            let inquiry = PaySky.inquire(&config, &payment()).await.unwrap();
            assert_eq!(inquiry.status, PaymentStatus::Paid);
            assert_eq!(inquiry.amount, Some(Money::egp(10_000)));
            assert_eq!(inquiry.transaction_id.as_deref(), Some("405205123456"));
            assert_all_sent_to(&http, "https://grey.paysky.io/");

            assert_webhook(
                &PaySky,
                &config,
                "paysky",
                Some(Money::egp(10_000)),
                ("\"Amount\":\"10000\"", "\"Amount\":\"10001\""),
            );
        })
        .await;
}

#[tokio::test]
async fn opay_cashier_status_refund_and_callback() {
    app()
        .scope(async || {
            let http = fake_provider("opay");
            let config = test_config("opay");

            let checkout = OPay.checkout(&config, &request()).await.unwrap();
            assert_eq!(
                checkout.provider_reference.as_deref(),
                Some("211004140885521681")
            );
            assert!(matches!(&checkout.action, CheckoutAction::Redirect { url } if url.contains("orderToken=")));

            let inquiry = OPay.inquire(&config, &payment()).await.unwrap();
            assert_eq!(inquiry.status, PaymentStatus::Paid);
            assert_eq!(inquiry.amount, Some(Money::egp(10_000)));

            let refund = OPay
                .refund(&config, &payment(), &RefundRequest::new(Money::egp(2_500)))
                .await
                .unwrap();
            assert_eq!(refund.status, OperationStatus::Succeeded);
            assert_eq!(refund.provider_id.as_deref(), Some("211004140885529999"));
            // The documented refund request carries one amount, the refund's, and is signed
            // over its alphabetically sorted JSON.
            http.assert_sent(|r| {
                r.url().ends_with("/payment/refund/create")
                    && r.body().starts_with(
                        br#"{"amount":{"currency":"EGP","total":2500},"country":"EG","originalReference":"pay_fixture","reference":"ref_"#,
                    )
            });
            http.assert_sent(|r| r.header("authorization").is_some_and(|v| v.starts_with("Bearer ")));
            assert_all_sent_to(&http, "https://sandboxapi.opaycheckout.com/");

            assert_webhook(
                &OPay,
                &config,
                "opay",
                Some(Money::egp(10_000)),
                ("\"amount\":\"10000\"", "\"amount\":\"10001\""),
            );
        })
        .await;
}

#[tokio::test]
async fn fawaterak_invoice_lookup_and_webhook() {
    app()
        .scope(async || {
            let http = fake_provider("fawaterak");
            let config = test_config("fawaterak");

            let checkout = Fawaterak.checkout(&config, &request()).await.unwrap();
            assert_eq!(checkout.provider_reference.as_deref(), Some("1000460"));
            assert!(matches!(&checkout.action, CheckoutAction::Redirect { url } if url.ends_with("/link/eESoaX8Gr2B5xmH")));

            let inquiry = Fawaterak
                .inquire(&config, &payment().provider_reference("1000460"))
                .await
                .unwrap();
            assert_eq!(inquiry.status, PaymentStatus::Paid);
            assert_eq!(inquiry.amount, Some(Money::egp(10_000)));
            assert_eq!(inquiry.method, Some(PaymentMethod::Card));
            assert_all_sent_to(&http, "https://staging.fawaterk.com/");

            // The hashKey does not cover the amount: the webhook carries none, the pipeline
            // settles from the inquiry.
            assert_webhook(
                &Fawaterak,
                &config,
                "fawaterak",
                None,
                ("\"payment_method\":\"Card\"", "\"payment_method\":\"Fawry\""),
            );
        })
        .await;
}

#[tokio::test]
async fn paytabs_page_query_and_ipn() {
    app()
        .scope(async || {
            let http = fake_provider("paytabs");
            // The IPN fixture belongs to profile 12345.
            let config = test_config("paytabs").option("profile_id", "12345");

            let checkout = PayTabs.checkout(&config, &request()).await.unwrap();
            assert_eq!(
                checkout.provider_reference.as_deref(),
                Some("TST2105900091714")
            );
            assert!(matches!(&checkout.action, CheckoutAction::Redirect { url } if url.contains("/payment/page/")));

            let inquiry = PayTabs
                .inquire(&config, &payment().provider_reference("TST2105900091714"))
                .await
                .unwrap();
            assert_eq!(inquiry.status, PaymentStatus::Paid);
            assert_eq!(inquiry.amount, Some(Money::egp(10_000)));
            assert_eq!(inquiry.method, Some(PaymentMethod::Card));
            assert_all_sent_to(&http, "https://secure-egypt.paytabs.com/");

            assert_webhook(
                &PayTabs,
                &config,
                "paytabs",
                Some(Money::egp(10_000)),
                ("\"cart_amount\":\"100.00\"", "\"cart_amount\":\"1.00\""),
            );
        })
        .await;
}

#[tokio::test]
async fn paytabs_follow_up_refund_and_void() {
    app()
        .scope(async || {
            // Follow-ups share the hosted-page URL, so they get their own answer.
            let http = laravel::http::client::fake().prevent_stray_requests().with(
                "*/payment/request",
                laravel::http::client::response().json(fixture("paytabs/follow_up.json").unwrap()),
            );
            let config = test_config("paytabs");
            let paid = payment().transaction_id("TST2105900091714");
            let refund = PayTabs
                .refund(&config, &paid, &RefundRequest::new(Money::egp(2_500)))
                .await
                .unwrap();
            assert_eq!(refund.status, OperationStatus::Succeeded);
            assert_eq!(refund.provider_id.as_deref(), Some("TST2105900091800"));
            let void = PayTabs.void(&config, &paid).await.unwrap();
            assert_eq!(void.status, OperationStatus::Succeeded);
            http.assert_sent_count(2);
        })
        .await;
}

#[tokio::test]
async fn stray_requests_fail() {
    app()
        .scope(async || {
            // Only Paymob is faked: a Fawry call has no fixture and must not reach the network.
            let _http = fake_provider("paymob");
            let result = Fawry.inquire(&test_config("fawry"), &payment()).await;
            assert!(result.is_err());
        })
        .await;
}

#[tokio::test]
async fn xpay_session_inquiry_refund_void_and_webhook() {
    app()
        .scope(async || {
            let http = fake_provider("xpay");
            let config = test_config("xpay");

            let checkout = XPay
                .checkout(
                    &config,
                    &request()
                        .method(PaymentMethod::Card)
                        .method(PaymentMethod::FawryReference),
                )
                .await
                .unwrap();
            assert_eq!(
                checkout.provider_reference.as_deref(),
                Some("cs_test_a1b2c3d4e5f6")
            );
            assert!(matches!(
                &checkout.action,
                CheckoutAction::Redirect { url } if url == "https://checkout.xpay.app/c/cs_test_a1b2c3d4e5f6"
            ));
            http.assert_sent(|r| {
                r.url() == "https://api.xpay.app/checkout/sessions"
                    && r.header("authorization") == Some("Bearer test-secret_key")
                    && r.header("x-api-version") == Some("2026-12-10")
                    && r.json::<serde_json::Value>().is_ok_and(|body| {
                        body["mode"] == "payment"
                            && body["uiMode"] == "hosted"
                            && body["currency"] == "EGP"
                            && body["lineItems"][0]["priceData"]["unitAmount"] == 10_000
                            && body["lineItems"][0]["quantity"] == 1
                            && body["paymentMethodTypes"] == serde_json::json!(["card", "fawry"])
                            && body["metadata"]["reference"] == REFERENCE
                            && body["afterCompletion"]["redirect"]["url"]
                                == "https://shop.test/egypay/return/x?session_id={CHECKOUT_SESSION_ID}"
                    })
            });

            let inquiry = XPay
                .inquire(&config, &payment().provider_reference("cs_test_a1b2c3d4e5f6"))
                .await
                .unwrap();
            assert_eq!(inquiry.status, PaymentStatus::Paid);
            assert_eq!(inquiry.amount, Some(Money::egp(10_000)));
            assert_eq!(inquiry.transaction_id.as_deref(), Some("pi_test_9f8e7d6c5b4a"));
            assert_eq!(inquiry.method, Some(PaymentMethod::Card));
            assert_eq!(inquiry.reference.as_deref(), Some(REFERENCE));

            let paid = payment().transaction_id("pi_test_9f8e7d6c5b4a");
            let refund = XPay
                .refund(&config, &paid, &RefundRequest::new(Money::egp(2_500)))
                .await
                .unwrap();
            assert_eq!(refund.status, OperationStatus::Succeeded);
            assert_eq!(refund.provider_id.as_deref(), Some("re_test_3c4d5e6f"));
            http.assert_sent(|r| {
                r.url() == "https://api.xpay.app/refunds"
                    && r.header("idempotency-key").is_some()
                    && r.json::<serde_json::Value>().is_ok_and(|body| {
                        body["paymentIntentId"] == "pi_test_9f8e7d6c5b4a" && body["amount"] == 2_500
                    })
            });
            let void = XPay.void(&config, &paid).await.unwrap();
            assert_eq!(void.status, OperationStatus::Succeeded);
            http.assert_sent(|r| {
                r.url() == "https://api.xpay.app/payment-intents/pi_test_9f8e7d6c5b4a/cancel"
            });
            assert_all_sent_to(&http, "https://api.xpay.app/");

            assert_webhook(
                &XPay,
                &config,
                "xpay",
                Some(Money::egp(10_000)),
                ("\"amountTotal\":10000", "\"amountTotal\":100"),
            );
        })
        .await;
}

#[tokio::test]
async fn kashier_saves_a_card_and_charges_it() {
    app()
        .scope(async || {
            let http = fake_provider("kashier");
            let config = test_config("kashier");

            // A checkout that saves the card asks the session to, under the customer's id.
            let saving = request()
                .customer(
                    Customer::new("Test", "Customer", "customer@example.com", "01234567891")
                        .id("01000000000"),
                )
                .save_card();
            Kashier.checkout(&config, &saving).await.unwrap();
            http.assert_sent(|r| {
                r.url() == "https://test-api.kashier.io/v3/payment/sessions"
                    && r.json::<serde_json::Value>().is_ok_and(|body| {
                        body["saveCard"] == "forced"
                            && body["customer"]["reference"] == "01000000000"
                    })
            });
            // No customer id: nothing to save the card under.
            assert!(matches!(
                Kashier.checkout(&config, &request().save_card()).await,
                Err(Error::InvalidRequest(_))
            ));

            // Once paid, the inquiry reads the card from Kashier's records (the transactions
            // fixture is the payment `0000000000`) and keeps it: the customer's list holds it.
            let paid = PaymentRef::new("0000000000", Money::egp(10_500))
                .provider_reference("00000000-0000-4000-8000-000000000002")
                .save_card_for("01000000000");
            let inquiry = Kashier.inquire(&config, &paid).await.unwrap();
            assert_eq!(inquiry.status, PaymentStatus::Paid);
            assert_eq!(inquiry.amount, Some(Money::egp(10_500)));
            let card = inquiry.card.expect("the saved card");
            assert_eq!(card.token, "00000000-0000-4000-8000-000000000001");
            assert_eq!(card.last_four.as_deref(), Some("2346"));
            let tokenization = egypay::drivers::kashier::tokenization_hash(
                "test-api_key",
                "test-merchant_id",
                "01000000000",
            );
            http.assert_sent(|r| {
                r.url()
                    .starts_with("https://test-fep.kashier.io/v3/cards/customer?")
                    && r.url().contains("customerReference=01000000000")
                    && r.header("kashier-hash") == Some(tokenization.as_str())
            });
            // The same payment, but another customer's list: no saved card.
            let other = PaymentRef::new("0000000000", Money::egp(10_500))
                .provider_reference("00000000-0000-4000-8000-000000000002")
                .save_card_for("someone-else");
            assert!(
                Kashier
                    .inquire(&config, &other)
                    .await
                    .unwrap()
                    .card
                    .is_none()
            );
            // A payment that didn't ask to save: no lookup, no card.
            let plain = PaymentRef::new("0000000000", Money::egp(10_500))
                .provider_reference("00000000-0000-4000-8000-000000000002");
            assert!(
                Kashier
                    .inquire(&config, &plain)
                    .await
                    .unwrap()
                    .card
                    .is_none()
            );

            // Charging it: the pay-with-token API, signed with the customer reference.
            let charge = CheckoutRequest::new(Money::egp(10_000))
                .reference("1697457648576")
                .customer(
                    Customer::new("Test", "Customer", "customer@example.com", "01234567891")
                        .id("01000000000"),
                )
                .webhook_url("https://shop.test/egypay/webhooks/kashier");
            let checkout = Kashier
                .charge_saved_card(&config, &charge, "00000000-0000-4000-8000-000000000001")
                .await
                .unwrap();
            assert_eq!(checkout.status, PaymentStatus::Paid);
            assert_eq!(checkout.amount, Money::egp(10_000));
            assert_eq!(
                checkout.provider_reference.as_deref(),
                Some("00000000-0000-4000-8000-000000000008")
            );
            let hash = egypay::drivers::kashier::order_hash(
                "test-api_key",
                "test-merchant_id",
                "1697457648576",
                "100.00",
                "EGP",
                Some("01000000000"),
            );
            http.assert_sent(|r| {
                r.url() == "https://test-fep.kashier.io/v3/orders"
                    && r.header("kashier-hash") == Some(hash.as_str())
                    && r.json::<serde_json::Value>().is_ok_and(|body| {
                        body["apiOperation"] == "PAY"
                            && body["paymentMethod"]["card"]["cardToken"]
                                == "00000000-0000-4000-8000-000000000001"
                            && body["customer"]["reference"] == "01000000000"
                            && body["interactionSource"] == "MOTO"
                            && body["order"]["amount"] == "100.00"
                            && body["reconciliation"]["webhookUrl"]
                                == "https://shop.test/egypay/webhooks/kashier"
                    })
            });
            assert!(
                !checkout
                    .raw_request
                    .to_string()
                    .contains("00000000-0000-4000-8000-000000000001"),
                "the token is redacted from the stored request"
            );
            // A charge without the customer's id can't be signed.
            assert!(matches!(
                Kashier
                    .charge_saved_card(&config, &request(), "00000000-0000-4000-8000-000000000001")
                    .await,
                Err(Error::InvalidRequest(_))
            ));

            // A charge has no session: its inquiry reads the transaction record, and its
            // refund targets the order.
            let charged = PaymentRef::new("0000000000", Money::egp(10_500))
                .provider_reference("00000000-0000-4000-8000-000000000002");
            let refund = Kashier
                .refund(&config, &charged, &RefundRequest::new(Money::egp(500)))
                .await
                .unwrap();
            assert_eq!(refund.status, OperationStatus::Succeeded);
            http.assert_sent(|r| {
                r.url()
                    == "https://test-fep.kashier.io/v3/orders/00000000-0000-4000-8000-000000000002"
            });
            for request in http.sent() {
                assert!(
                    request.url().starts_with("https://test-api.kashier.io/")
                        || request.url().starts_with("https://test-fep.kashier.io/"),
                    "unexpected request to {}",
                    request.url()
                );
            }
        })
        .await;
}

#[tokio::test]
async fn myfatoorah_payment_inquiry_refund_methods_and_webhook() {
    app()
        .scope(async || {
            let http = fake_provider("myfatoorah");
            let config = test_config("myfatoorah");

            let checkout = MyFatoorah
                .checkout(&config, &request().method(PaymentMethod::Card))
                .await
                .unwrap();
            assert_eq!(checkout.provider_reference.as_deref(), Some("7323798"));
            assert_eq!(checkout.status, PaymentStatus::Pending);
            assert!(matches!(
                &checkout.action,
                CheckoutAction::Redirect { url } if url.starts_with("https://demo.MyFatoorah.com/")
            ));
            http.assert_sent(|r| {
                r.url() == "https://apitest.myfatoorah.com/v3/payments"
                    && r.header("authorization") == Some("Bearer test-api_key")
                    && r.json::<serde_json::Value>().is_ok_and(|body| {
                        body["Order"]["Amount"] == serde_json::json!(100.0)
                            && body["Order"]["Currency"] == "EGP"
                            && body["Order"]["ExternalIdentifier"] == REFERENCE
                            && body["PaymentMethod"] == "CARD"
                            && body["IntegrationUrls"]["Redirection"]
                                == "https://shop.test/egypay/return/x?reference=pay_fixture"
                            && body["IntegrationUrls"]["Webhook"]
                                == "https://shop.test/egypay/webhooks/x"
                    })
            });
            // No method: the page with every method the account has.
            MyFatoorah.checkout(&config, &request()).await.unwrap();
            http.assert_sent(|r| {
                r.json::<serde_json::Value>().is_ok_and(|body| {
                    body.get("Order").is_some() && body.get("PaymentMethod").is_none()
                })
            });

            let inquiry = MyFatoorah
                .inquire(&config, &payment().provider_reference("7323798"))
                .await
                .unwrap();
            assert_eq!(inquiry.status, PaymentStatus::Paid);
            assert_eq!(inquiry.amount, Some(Money::egp(10_000)));
            assert_eq!(
                inquiry.transaction_id.as_deref(),
                Some("07077323798392274173")
            );
            assert_eq!(inquiry.refunded, None);
            http.assert_sent(|r| r.url() == "https://apitest.myfatoorah.com/v3/invoices/7323798");
            http.assert_sent(|r| {
                r.url() == "https://apitest.myfatoorah.com/v2/GetRefundStatus"
                    && r.json::<serde_json::Value>().is_ok_and(|body| {
                        body["Key"] == "7323798" && body["KeyType"] == "InvoiceId"
                    })
            });
            // A lost create answer: the invoice is found by the reference.
            MyFatoorah.inquire(&config, &payment()).await.unwrap();
            http.assert_sent(|r| {
                r.url()
                    == "https://apitest.myfatoorah.com/v3/invoices/externalIdentifier/pay_fixture"
            });

            let refund = MyFatoorah
                .refund(
                    &config,
                    &payment().transaction_id("07077323798392274173"),
                    &RefundRequest::new(Money::egp(2_500)).refund_reference("rf_1"),
                )
                .await
                .unwrap();
            assert_eq!(
                refund.status,
                OperationStatus::Pending,
                "MyFatoorah reviews refunds"
            );
            assert_eq!(refund.provider_id.as_deref(), Some("309963"));
            http.assert_sent(|r| {
                r.url() == "https://apitest.myfatoorah.com/v3/refunds"
                    && r.json::<serde_json::Value>().is_ok_and(|body| {
                        body["PaymentId"] == "07077323798392274173"
                            && body["Amount"] == serde_json::json!(25.0)
                            && body["ExternalIdentifier"] == "rf_1"
                    })
            });

            let methods = MyFatoorah
                .provider_methods(&config, &Money::egp(10_000))
                .await
                .unwrap();
            assert_eq!(methods.len(), 2);
            http.assert_sent(|r| {
                r.url() == "https://apitest.myfatoorah.com/v2/InitiatePayment"
                    && r.json::<serde_json::Value>().is_ok_and(|body| {
                        body["InvoiceAmount"] == serde_json::json!(100.0)
                            && body["CurrencyIso"] == "EGP"
                    })
            });
            assert_all_sent_to(&http, "https://apitest.myfatoorah.com/");

            assert_webhook(
                &MyFatoorah,
                &config,
                "myfatoorah",
                None,
                ("\"Status\":\"SUCCESS\"", "\"Status\":\"FAILED\""),
            );
        })
        .await;
}

#[tokio::test]
async fn myfatoorah_refusals_are_provider_errors() {
    app()
        .scope(async || {
            let _http = laravel::http::client::fake().prevent_stray_requests().with(
                "*/v3/payments",
                laravel::http::client::response().json(serde_json::json!({
                    "IsSuccess": false,
                    "Message": "",
                    "ValidationErrors": [{"Name": "Order.Amount", "Error": "must be greater than 0"}],
                    "Data": null
                })),
            );
            let error = MyFatoorah
                .checkout(&test_config("myfatoorah"), &request())
                .await
                .unwrap_err();
            assert!(
                error.to_string().contains("Order.Amount: must be greater than 0"),
                "{error}"
            );
            assert!(!error.is_ambiguous(), "MyFatoorah refused it: nothing was created");
        })
        .await;
}

#[tokio::test]
async fn myfatoorah_settles_when_the_refund_status_is_unavailable() {
    app()
        .scope(async || {
            for answer in [
                laravel::http::client::response().status(500).body("error"),
                laravel::http::client::response().json(serde_json::json!({
                    "IsSuccess": false, "Message": "No refunds", "Data": null
                })),
            ] {
                let _http = laravel::http::client::fake()
                    .prevent_stray_requests()
                    .with("*/v2/GetRefundStatus", answer)
                    .with(
                        "*/v3/invoices/*",
                        laravel::http::client::response()
                            .json(fixture("myfatoorah/invoice.json").unwrap()),
                    );
                let inquiry = MyFatoorah
                    .inquire(
                        &test_config("myfatoorah"),
                        &payment().provider_reference("7323798"),
                    )
                    .await
                    .unwrap();
                assert_eq!(inquiry.status, PaymentStatus::Paid);
                assert_eq!(inquiry.refunded, None);
            }
        })
        .await;
}
