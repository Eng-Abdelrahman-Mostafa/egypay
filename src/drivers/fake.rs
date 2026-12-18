//! The fake driver, for application tests: no network, scripted outcomes, signed webhooks and
//! recorded calls.
//!
//! ```
//! use egypay::drivers::fake::FakeGateway;
//! use egypay::{CheckoutRequest, Money, PaymentStatus};
//!
//! # tokio_test_block(async {
//! let fake = FakeGateway::new();
//! let config = FakeGateway::config();
//! let checkout = fake
//!     .checkout_with(&config, &CheckoutRequest::new(Money::egp(10_000)).reference("pay_1"))
//!     .await
//!     .unwrap();
//! assert_eq!(checkout.link(), Some("https://fake.egypay.test/checkout/pay_1"));
//!
//! fake.set_status("pay_1", PaymentStatus::Paid);
//! fake.assert_checkout_count(1);
//! # });
//! # fn tokio_test_block(f: impl std::future::Future<Output = ()>) {
//! #     tokio::runtime::Builder::new_current_thread().build().unwrap().block_on(f)
//! # }
//! ```

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex, PoisonError};

use async_trait::async_trait;
use serde_json::{Value, json};

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest};
use crate::config::DriverConfig;
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, CardToken, ConfigKeys, Gateway, IncomingRequest, Inquiry, OperationResult,
    OperationStatus, PaymentRef, RefundRequest, ReturnOutcome, WebhookEvent, WebhookKind,
};
use crate::method::PaymentMethod;
use crate::money::{Currency, Money};
use crate::signature::{hex_eq, hmac_sha256_hex};
use crate::status::PaymentStatus;

/// The header carrying the fake webhook signature.
pub const SIGNATURE_HEADER: &str = "x-egypay-fake-signature";
/// The secret [`FakeGateway::config`] uses.
pub const TEST_SECRET: &str = "egypay-fake-webhook-secret";

#[derive(Debug, Default)]
struct State {
    statuses: BTreeMap<String, PaymentStatus>,
    amounts: BTreeMap<String, Money>,
    checkouts: Vec<CheckoutRequest>,
    refunds: Vec<(String, Money)>,
    voids: Vec<String>,
    inquiries: Vec<String>,
    fail_next: Option<Error>,
    fail_checkouts: Option<Error>,
    cards: BTreeMap<String, CardToken>,
    saved_card_charges: Vec<(String, String)>,
}

/// A driver that answers from memory. Clones share state.
#[derive(Debug, Clone, Default)]
pub struct FakeGateway {
    state: Arc<Mutex<State>>,
}

impl FakeGateway {
    /// A fresh fake.
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// A config for the fake with the [`TEST_SECRET`].
    #[must_use]
    pub fn config() -> DriverConfig {
        DriverConfig::new("fake").credential("secret", TEST_SECRET)
    }

    fn state(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Make inquiries for `reference` return `status`.
    pub fn set_status(&self, reference: &str, status: PaymentStatus) {
        self.state().statuses.insert(reference.to_owned(), status);
    }

    /// Make inquiries report `amount` for `reference` (defaults to the checkout amount).
    pub fn set_amount(&self, reference: &str, amount: Money) {
        self.state().amounts.insert(reference.to_owned(), amount);
    }

    /// Make the next call fail with `error`.
    pub fn fail_next(&self, error: Error) {
        self.state().fail_next = Some(error);
    }

    /// Make every checkout fail with `error` until [`clear_checkout_failures`](Self::clear_checkout_failures)
    /// (a gateway that is down or refusing). Inquiries keep working.
    pub fn fail_checkouts(&self, error: Error) {
        self.state().fail_checkouts = Some(error);
    }

    /// Let checkouts succeed again.
    pub fn clear_checkout_failures(&self) {
        self.state().fail_checkouts = None;
    }

    /// The saved-card charges received, as `(reference, token)`.
    #[must_use]
    pub fn saved_card_charges(&self) -> Vec<(String, String)> {
        self.state().saved_card_charges.clone()
    }

    /// The token the fake saves for a checkout asked to save the card (option `save_card`).
    #[must_use]
    pub fn token_for(reference: &str) -> String {
        format!("tok_{reference}")
    }

    fn take_failure(&self) -> Result<()> {
        match self.state().fail_next.take() {
            Some(error) => Err(error),
            None => Ok(()),
        }
    }

    /// Start a checkout without going through a manager.
    ///
    /// # Errors
    ///
    /// As [`Gateway::checkout`].
    pub async fn checkout_with(
        &self,
        config: &DriverConfig,
        request: &CheckoutRequest,
    ) -> Result<Checkout> {
        self.checkout(config, request).await
    }

    /// Record a refund as if the provider made it without egypay hearing back (a timed-out call,
    /// the provider's dashboard): inquiries report it from now on.
    pub fn record_refund(&self, reference: &str, amount: Money) {
        self.state().refunds.push((reference.to_owned(), amount));
    }

    /// The checkout requests received.
    #[must_use]
    pub fn checkouts(&self) -> Vec<CheckoutRequest> {
        self.state().checkouts.clone()
    }

    /// The refunds received, as `(reference, amount)`.
    #[must_use]
    pub fn refunds(&self) -> Vec<(String, Money)> {
        self.state().refunds.clone()
    }

    /// The references voided.
    #[must_use]
    pub fn voids(&self) -> Vec<String> {
        self.state().voids.clone()
    }

    /// The references inquired.
    #[must_use]
    pub fn inquiries(&self) -> Vec<String> {
        self.state().inquiries.clone()
    }

    /// Assert how many checkouts were started.
    ///
    /// # Panics
    ///
    /// When the count differs.
    #[track_caller]
    pub fn assert_checkout_count(&self, expected: usize) {
        let actual = self.state().checkouts.len();
        assert_eq!(
            actual, expected,
            "expected {expected} fake checkouts, got {actual}"
        );
    }

    /// Assert that a refund of `amount` was sent for `reference`.
    ///
    /// # Panics
    ///
    /// When it wasn't.
    #[track_caller]
    pub fn assert_refunded(&self, reference: &str, amount: &Money) {
        let refunds = self.refunds();
        assert!(
            refunds.iter().any(|(r, a)| r == reference && a == amount),
            "no fake refund of {amount} for {reference}; refunds: {refunds:?}"
        );
    }

    /// A signed webhook request for the fake driver (signed with `secret`).
    #[must_use]
    pub fn webhook(secret: &str, payload: &Value) -> IncomingRequest {
        let body = payload.to_string();
        let signature = hmac_sha256_hex(secret.as_bytes(), body.as_bytes());
        IncomingRequest::post(body.into_bytes())
            .header("content-type", "application/json")
            .header(SIGNATURE_HEADER, signature)
    }

    /// A signed "paid" webhook for `reference` and `amount`, with [`TEST_SECRET`].
    #[must_use]
    pub fn paid_webhook(reference: &str, amount: &Money) -> IncomingRequest {
        Self::webhook(
            TEST_SECRET,
            &json!({
                "event_id": format!("evt_{reference}_paid"),
                "reference": reference,
                "transaction_id": format!("txn_{reference}"),
                "status": "paid",
                "amount_minor": amount.minor,
                "currency": amount.currency.code(),
            }),
        )
    }
}

#[async_trait]
impl Gateway for FakeGateway {
    fn name(&self) -> &'static str {
        "fake"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(&["secret"], &[], &["secret"])
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities {
            operations: vec![
                Operation::Checkout,
                Operation::Inquire,
                Operation::Refund,
                Operation::Void,
                Operation::Capture,
                Operation::Cancel,
                Operation::Webhook,
                Operation::Return,
                Operation::ChargeSavedCard,
            ],
            methods: vec![
                "card",
                "wallet",
                "fawry_reference",
                "kiosk",
                "bnpl",
                "meeza",
            ],
            signature_covers_outcome: true,
            signed_timestamp: false,
            partial_refunds: true,
            currencies: crate::gateway::CurrencyFacts::default(),
        }
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        request.validate()?;
        if let Some(error) = self.state().fail_checkouts.clone() {
            return Err(error);
        }
        self.take_failure()?;
        let mut state = self.state();
        state.checkouts.push(request.clone());
        let save = request
            .options
            .get("save_card")
            .is_some_and(|value| value.as_bool() == Some(true) || value.as_str() == Some("true"));
        if save {
            state.cards.insert(
                request.reference.clone(),
                CardToken::new(Self::token_for(&request.reference))
                    .last_four("4242")
                    .brand("visa"),
            );
        }
        state
            .amounts
            .entry(request.reference.clone())
            .or_insert_with(|| request.amount.clone());
        drop(state);
        let action = match request.primary_method() {
            Some(method) if method.is_reference_code() => CheckoutAction::ReferenceCode {
                code: format!("9{:08}", request.reference.len() * 1_000 + 7),
                network: match method {
                    PaymentMethod::Kiosk { .. } => "kiosk".into(),
                    _ => "fawry".into(),
                },
                expires_at: None,
                qr_code: None,
            },
            _ => CheckoutAction::Redirect {
                url: format!("https://fake.egypay.test/checkout/{}", request.reference),
            },
        };
        let raw_request = serde_json::to_value(request).unwrap_or(Value::Null);
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: Some(format!("fake_{}", request.reference)),
            status: PaymentStatus::Pending,
            action,
            amount: request.amount.clone(),
            raw_request,
            raw_response: json!({"id": format!("fake_{}", request.reference)}),
        })
    }

    async fn inquire(&self, _config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        self.take_failure()?;
        let mut state = self.state();
        state.inquiries.push(payment.reference.clone());
        let status = state
            .statuses
            .get(&payment.reference)
            .copied()
            .unwrap_or(PaymentStatus::Pending);
        let amount = state
            .amounts
            .get(&payment.reference)
            .cloned()
            .unwrap_or_else(|| payment.amount.clone());
        // Refunds the fake made show in its answers, as a provider's would.
        let refunded: i64 = state
            .refunds
            .iter()
            .filter(|(reference, _)| *reference == payment.reference)
            .map(|(_, money)| money.minor)
            .sum();
        drop(state);
        let status = if refunded > 0 && status.is_paid() {
            if refunded >= amount.minor {
                PaymentStatus::Refunded
            } else {
                PaymentStatus::PartiallyRefunded
            }
        } else {
            status
        };
        let mut inquiry = Inquiry::new(status, status.as_str());
        if status.is_paid() {
            inquiry.card = self.state().cards.get(&payment.reference).cloned();
        }
        if refunded > 0 {
            inquiry.refunded = Some(Money::new(refunded, amount.currency.clone()));
        }
        inquiry.reference = Some(payment.reference.clone());
        inquiry.provider_reference = Some(format!("fake_{}", payment.reference));
        inquiry.transaction_id = Some(format!("txn_{}", payment.reference));
        inquiry.amount = Some(amount);
        inquiry.raw = json!({"status": status});
        Ok(inquiry)
    }

    async fn charge_saved_card(
        &self,
        config: &DriverConfig,
        request: &CheckoutRequest,
        token: &str,
    ) -> Result<Checkout> {
        self.take_failure()?;
        if !token.starts_with("tok_") {
            return Err(Error::Provider {
                driver: config.name.clone(),
                status: Some(422),
                code: Some("invalid_token".into()),
                message: "unknown card token".into(),
            });
        }
        let mut state = self.state();
        state
            .saved_card_charges
            .push((request.reference.clone(), token.to_owned()));
        state.checkouts.push(request.clone());
        state
            .amounts
            .insert(request.reference.clone(), request.amount.clone());
        state
            .statuses
            .insert(request.reference.clone(), PaymentStatus::Paid);
        drop(state);
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: Some(format!("fake_{}", request.reference)),
            status: PaymentStatus::Paid,
            action: CheckoutAction::AwaitApproval {
                channel: "saved_card".into(),
                qr_code: None,
            },
            amount: request.amount.clone(),
            raw_request: json!({"reference": request.reference, "token": "[redacted]"}),
            raw_response: json!({"status": "paid"}),
        })
    }

    async fn refund(
        &self,
        _config: &DriverConfig,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        self.take_failure()?;
        self.state()
            .refunds
            .push((payment.reference.clone(), request.amount.clone()));
        Ok(OperationResult {
            status: OperationStatus::Succeeded,
            provider_id: Some(format!("fake_refund_{}", request.refund_reference)),
            amount: request.amount.clone(),
            raw: json!({"refunded": request.amount.minor}),
        })
    }

    async fn void(&self, _config: &DriverConfig, payment: &PaymentRef) -> Result<OperationResult> {
        self.take_failure()?;
        self.state().voids.push(payment.reference.clone());
        Ok(OperationResult {
            status: OperationStatus::Succeeded,
            provider_id: Some(format!("fake_void_{}", payment.reference)),
            amount: payment.amount.clone(),
            raw: json!({"voided": true}),
        })
    }

    async fn capture(
        &self,
        _config: &DriverConfig,
        payment: &PaymentRef,
        amount: &Money,
    ) -> Result<OperationResult> {
        self.take_failure()?;
        Ok(OperationResult {
            status: OperationStatus::Succeeded,
            provider_id: Some(format!("fake_capture_{}", payment.reference)),
            amount: amount.clone(),
            raw: json!({"captured": amount.minor}),
        })
    }

    async fn cancel(
        &self,
        _config: &DriverConfig,
        payment: &PaymentRef,
    ) -> Result<OperationResult> {
        self.take_failure()?;
        self.set_status(&payment.reference, PaymentStatus::Cancelled);
        Ok(OperationResult {
            status: OperationStatus::Succeeded,
            provider_id: None,
            amount: payment.amount.clone(),
            raw: json!({"cancelled": true}),
        })
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        let secret = config.secret("secret")?;
        let signature = request
            .header_value(SIGNATURE_HEADER)
            .ok_or_else(|| Error::missing_signature(&config.name))?;
        let expected = hmac_sha256_hex(secret.expose().as_bytes(), &request.body);
        if !hex_eq(&expected, signature) {
            return Err(Error::invalid_signature(&config.name));
        }
        let payload = request.json(&config.name)?;
        let field = |key: &str| payload.get(key).and_then(Value::as_str).map(str::to_owned);
        let status: PaymentStatus = field("status")
            .ok_or_else(|| Error::decode(&config.name, "`status` is missing"))?
            .parse()?;
        let currency = field("currency")
            .map(|code| Currency::new(&code))
            .transpose()?
            .unwrap_or(Currency::EGP);
        let mut event = WebhookEvent::new(
            &config.name,
            status,
            status.as_str(),
            field("event_id").unwrap_or_else(|| crate::signature::sha256_hex(&request.body)),
        );
        event.kind = match field("kind").as_deref() {
            Some("refund") => WebhookKind::Refund,
            Some("void") => WebhookKind::Void,
            _ => WebhookKind::Payment,
        };
        event.reference = field("reference");
        event.transaction_id = field("transaction_id");
        event.provider_reference = event.reference.as_ref().map(|r| format!("fake_{r}"));
        event.amount = payload
            .get("amount_minor")
            .and_then(Value::as_i64)
            .map(|minor| Money::new(minor, currency));
        event.card = field("card_token").map(|token| {
            let mut card = CardToken::new(token);
            card.last_four = field("card_last_four");
            card.brand = field("card_brand");
            card
        });
        event.raw = crate::secret::redacted(&payload, &config.secret_values());
        Ok(event)
    }

    fn verify_return(
        &self,
        _config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<ReturnOutcome> {
        Ok(ReturnOutcome {
            reference: request.fields().get("reference").cloned(),
            provider_reference: None,
            verified: false,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn scripted_outcomes_and_signed_webhooks() {
        let fake = FakeGateway::new();
        let config = FakeGateway::config();
        let request = CheckoutRequest::new(Money::egp(500))
            .reference("pay_a")
            .method(PaymentMethod::FawryReference);
        let checkout = fake.checkout(&config, &request).await.unwrap();
        assert!(matches!(
            checkout.action,
            CheckoutAction::ReferenceCode { .. }
        ));
        fake.assert_checkout_count(1);

        let payment = PaymentRef::new("pay_a", Money::egp(500));
        assert_eq!(
            fake.inquire(&config, &payment).await.unwrap().status,
            PaymentStatus::Pending
        );
        fake.set_status("pay_a", PaymentStatus::Paid);
        assert_eq!(
            fake.inquire(&config, &payment).await.unwrap().status,
            PaymentStatus::Paid
        );

        fake.fail_next(Error::Http {
            driver: "fake".into(),
            message: "down".into(),
            timeout: true,
            connected: true,
        });
        assert!(fake.inquire(&config, &payment).await.is_err());
        assert!(fake.inquire(&config, &payment).await.is_ok());

        let event = fake
            .parse_webhook(
                &config,
                &FakeGateway::paid_webhook("pay_a", &Money::egp(500)),
            )
            .unwrap();
        assert_eq!(event.status, PaymentStatus::Paid);
        assert_eq!(event.amount, Some(Money::egp(500)));
        assert_eq!(event.reference.as_deref(), Some("pay_a"));

        let mut forged = FakeGateway::paid_webhook("pay_a", &Money::egp(500));
        forged.body = br#"{"reference":"pay_a","status":"paid","amount_minor":1}"#.to_vec();
        assert!(matches!(
            fake.parse_webhook(&config, &forged),
            Err(Error::InvalidSignature { .. })
        ));
        let mut unsigned = FakeGateway::paid_webhook("pay_a", &Money::egp(500));
        unsigned.headers.clear();
        assert!(matches!(
            fake.parse_webhook(&config, &unsigned),
            Err(Error::MissingSignature { .. })
        ));
        assert!(matches!(
            fake.parse_webhook(
                &DriverConfig::new("fake"),
                &FakeGateway::paid_webhook("pay_a", &Money::egp(1))
            ),
            Err(Error::NotConfigured { .. })
        ));

        fake.refund(&config, &payment, &RefundRequest::new(Money::egp(100)))
            .await
            .unwrap();
        fake.assert_refunded("pay_a", &Money::egp(100));
    }
}
