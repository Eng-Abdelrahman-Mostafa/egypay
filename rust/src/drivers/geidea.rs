//! Geidea: Checkout v2 sessions (hosted page / JS SDK), order inquiry, refund, void, cancel and
//! signed callbacks.
//!
//! Credentials: `api_password`. Options: `public_key` (the merchant public key), `base_url`
//! (`https://api.merchant.geidea.net`; KSA and UAE have their own hosts), `checkout_url`,
//! `script_url`, `refund_path`.
//!
//! Geidea has no separate sandbox host: test or live is decided by the credentials. The session
//! id is the checkout's provider reference; the order id arrives with the callback and becomes
//! the transaction id (inquiries, refunds and voids need it).

use async_trait::async_trait;
use serde_json::{Value, json};

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest};
use crate::config::DriverConfig;
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, ConfigKeys, Gateway, IncomingRequest, Inquiry, OperationResult, OperationStatus,
    PaymentRef, RefundRequest, WebhookEvent, WebhookKind, value_text,
};
use crate::http::{Http, HttpResponse, first_text, text};
use crate::method::{PaymentMethod, WalletProvider};
use crate::money::{Currency, Money};
use crate::signature::{exact_eq, hmac_sha256_base64};
use crate::status::PaymentStatus;

const API: &str = "https://api.merchant.geidea.net";

fn api(config: &DriverConfig) -> String {
    config.base_url(API, API)
}

/// The timestamp format Geidea's samples send (`2/21/2024 5:16:48 AM`, UTC).
#[must_use]
pub fn timestamp() -> String {
    crate::now()
        .timestamp()
        .strftime("%-m/%-d/%Y %-I:%M:%S %p")
        .to_string()
}

/// A major-unit amount with exactly two decimals, as Geidea signs it.
fn two_dp(value: &Value) -> String {
    Money::from_json_major(value, Currency::EGP)
        .map(|money| money.to_decimal_string())
        .unwrap_or_else(|_| value_text(value))
}

/// The session request's signature:
/// `base64(HMAC_SHA256(api_password, public_key + amount + currency + reference + timestamp))`.
#[must_use]
pub fn session_signature(
    api_password: &str,
    public_key: &str,
    amount: &str,
    currency: &str,
    reference: &str,
    timestamp: &str,
) -> String {
    hmac_sha256_base64(
        api_password.as_bytes(),
        format!("{public_key}{amount}{currency}{reference}{timestamp}").as_bytes(),
    )
}

/// The string a callback is signed over (without the key).
#[must_use]
pub fn callback_string(public_key: &str, order: &Value, timestamp: &str) -> String {
    let field = |key: &str| order.get(key).map(value_text).unwrap_or_default();
    format!(
        "{public_key}{}{}{}{}{}{timestamp}",
        order.get("amount").map(two_dp).unwrap_or_default(),
        field("currency"),
        field("orderId"),
        field("status"),
        field("merchantReferenceId"),
    )
}

/// Normalise an order's `status` / `detailedStatus`.
#[must_use]
pub fn status_of(order: &Value) -> (PaymentStatus, String) {
    let status = text(order, "/status").unwrap_or_default();
    let detailed = text(order, "/detailedStatus").unwrap_or_default();
    let raw = if detailed.is_empty() {
        status.clone()
    } else {
        format!("{status}/{detailed}")
    };
    let normalised = match detailed.to_ascii_lowercase().as_str() {
        "paid" | "captured" => {
            if status.eq_ignore_ascii_case("success") {
                PaymentStatus::Paid
            } else {
                PaymentStatus::Pending
            }
        }
        "authorized" => PaymentStatus::Authorized,
        "refunded" => PaymentStatus::Refunded,
        "partiallyrefunded" | "partially_refunded" => PaymentStatus::PartiallyRefunded,
        "voided" | "reversed" => PaymentStatus::Voided,
        "cancelled" | "canceled" => PaymentStatus::Cancelled,
        "expired" => PaymentStatus::Expired,
        "failed" | "declined" | "authenticationfailed" => PaymentStatus::Failed,
        _ => match status.to_ascii_lowercase().as_str() {
            "failed" => PaymentStatus::Failed,
            _ => PaymentStatus::Pending,
        },
    };
    (normalised, raw)
}

fn method_of(order: &Value) -> Option<PaymentMethod> {
    let kind = first_text(
        order,
        &[
            "/paymentMethod/type",
            "/transactions/0/paymentMethod/type",
            "/paymentMethod/brand",
        ],
    )?
    .to_ascii_lowercase();
    Some(match kind.as_str() {
        "card" | "visa" | "mastercard" => PaymentMethod::Card,
        "meeza" | "meezadigital" => PaymentMethod::Meeza,
        "valu" => PaymentMethod::VALU,
        "applepay" | "apple_pay" => PaymentMethod::ApplePay,
        "wallet" => PaymentMethod::Wallet {
            provider: WalletProvider::Any,
        },
        other => PaymentMethod::other(other),
    })
}

fn money_of(order: &Value) -> Option<Money> {
    let currency = text(order, "/currency")
        .and_then(|code| Currency::new(&code).ok())
        .unwrap_or(Currency::EGP);
    Money::from_json_major(order.get("amount")?, currency).ok()
}

fn error_fields(body: &Value) -> (Option<String>, Option<String>) {
    (
        first_text(body, &["/detailedResponseCode", "/responseCode"]),
        first_text(
            body,
            &["/detailedResponseMessage", "/responseMessage", "/title"],
        ),
    )
}

fn basic(config: &DriverConfig) -> Result<Vec<(&'static str, String)>> {
    use base64::Engine as _;
    let public_key = config.require("public_key")?;
    let password = config.secret("api_password")?;
    let token = base64::engine::general_purpose::STANDARD
        .encode(format!("{public_key}:{}", password.expose()));
    Ok(vec![("Authorization", format!("Basic {token}"))])
}

fn ensure_ok(http: &Http<'_>, response: HttpResponse) -> Result<HttpResponse> {
    let response = http.ensure(response, error_fields)?;
    if text(&response.body, "/responseCode").is_some_and(|code| code != "000") {
        return Err(http.provider_error(&response, error_fields));
    }
    Ok(response)
}

/// Geidea.
#[derive(Debug, Clone, Copy, Default)]
pub struct Geidea;

#[async_trait]
impl Gateway for Geidea {
    fn name(&self) -> &'static str {
        "geidea"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(
            &["api_password"],
            &[
                "public_key",
                "base_url",
                "checkout_url",
                "script_url",
                "refund_path",
            ],
            &["api_password", "public_key"],
        )
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities {
            operations: vec![
                Operation::Checkout,
                Operation::Inquire,
                Operation::Refund,
                Operation::Void,
                Operation::Cancel,
                Operation::Webhook,
                Operation::Return,
            ],
            methods: vec!["card", "meeza", "bnpl", "bank_installments", "apple_pay"],
            // `detailedStatus`, which tells paid from authorised or refunded, is not signed.
            signature_covers_outcome: false,
            signed_timestamp: false,
            partial_refunds: true,
            currencies: crate::gateway::CurrencyFacts::default(),
        }
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let headers = basic(config)?;
        let public_key = config.require("public_key")?.to_owned();
        let password = config.secret("api_password")?.expose().to_owned();
        let amount = request.amount.to_decimal_string();
        let currency = request.amount.currency.code().to_owned();
        let timestamp = timestamp();
        let signature = session_signature(
            &password,
            &public_key,
            &amount,
            &currency,
            &request.reference,
            &timestamp,
        );
        let amount_value: Value = serde_json::from_str(&amount)
            .map_err(|error| Error::InvalidRequest(error.to_string()))?;
        let mut body = json!({
            "amount": amount_value,
            "currency": currency,
            "timestamp": timestamp,
            "merchantReferenceId": request.reference,
            "signature": signature,
            "paymentOperation": "Pay",
            "language": request.language.code(),
        });
        if let Some(url) = &request.webhook_url {
            body["callbackUrl"] = Value::String(url.clone());
        }
        if let Some(url) = &request.return_url {
            body["returnUrl"] = Value::String(url.clone());
        }
        let customer = &request.customer;
        if !customer.email.is_empty() || !customer.phone.is_empty() {
            body["customer"] = json!({"email": customer.email, "phoneNumber": customer.phone});
        }
        if !request.metadata.is_empty() {
            body["metadata"] =
                json!({"custom": Value::Object(request.metadata.clone()).to_string()});
        }
        let http = Http::new(config);
        let response = http
            .post_json(
                &format!("{}/payment-intent/api/v2/direct/session", api(config)),
                &headers,
                &body,
            )
            .await?;
        let response = ensure_ok(&http, response)?;
        let session = text(&response.body, "/session/id")
            .ok_or_else(|| Error::decode(&config.name, "the session response has no session.id"))?;
        let url = config.get("checkout_url").map_or_else(
            || format!("https://www.merchant.geidea.net/hpp/checkout/?{session}"),
            |base| format!("{base}{session}"),
        );
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: Some(session.clone()),
            status: PaymentStatus::Pending,
            action: CheckoutAction::HostedSession {
                session_id: session,
                url,
                script_url: Some(
                    config
                        .get("script_url")
                        .unwrap_or("https://www.merchant.geidea.net/hpp/geideaCheckout.min.js")
                        .to_owned(),
                ),
                public_key: None,
            },
            amount: request.amount.clone(),
            raw_request: http.redact(&body),
            raw_response: http.redact(&response.body),
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let order_id = payment.require_transaction_id(&config.name)?;
        let http = Http::new(config);
        let response = http
            .get(
                &format!("{}/pgw/api/v1/direct/order/{order_id}", api(config)),
                &basic(config)?,
                &[],
            )
            .await?;
        let response = ensure_ok(&http, response)?;
        let order = response.body.get("order").cloned().unwrap_or(Value::Null);
        let (status, raw_status) = status_of(&order);
        let mut inquiry = Inquiry::new(status, raw_status);
        inquiry.reference =
            text(&order, "/merchantReferenceId").or_else(|| Some(payment.reference.clone()));
        inquiry.provider_reference = payment.provider_reference.clone();
        inquiry.transaction_id = text(&order, "/orderId");
        inquiry.amount = money_of(&order);
        inquiry.refunded = order
            .get("totalRefundedAmount")
            .and_then(|v| Money::from_json_major(v, payment.amount.currency.clone()).ok())
            .filter(|money| money.minor > 0);
        inquiry.method = method_of(&order);
        inquiry.raw = http.redact(&response.body);
        Ok(inquiry)
    }

    async fn refund(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        let order_id = payment.require_transaction_id(&config.name)?.to_owned();
        let public_key = config.require("public_key")?.to_owned();
        let password = config.secret("api_password")?.expose().to_owned();
        let amount = request.amount.to_decimal_string();
        let timestamp = timestamp();
        let signature = hmac_sha256_base64(
            password.as_bytes(),
            format!("{timestamp}{public_key}{amount}{order_id}").as_bytes(),
        );
        let amount_value: Value = serde_json::from_str(&amount)
            .map_err(|error| Error::InvalidRequest(error.to_string()))?;
        let body = json!({
            "orderId": order_id,
            "refundAmount": amount_value,
            "timestamp": timestamp,
            "signature": signature,
        });
        let path = config
            .get("refund_path")
            .unwrap_or("/pgw/api/v2/direct/refund");
        self.operate(config, path, &body, request.amount.clone())
            .await
    }

    async fn void(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<OperationResult> {
        let order_id = payment.require_transaction_id(&config.name)?;
        // The documented void request has `orderId` (and an optional `callbackUrl`) only.
        let body = json!({"orderId": order_id});
        self.operate(
            config,
            "/pgw/api/v3/direct/void",
            &body,
            payment.amount.clone(),
        )
        .await
    }

    async fn cancel(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<OperationResult> {
        let order_id = payment.require_transaction_id(&config.name)?;
        // `reason` is one of the documented `CancelledByUser`, `TimedOut`, `TimedOutOn3DS`.
        let body = json!({"orderId": order_id, "reason": "CancelledByUser"});
        self.operate(
            config,
            "/pgw/api/v1/direct/cancel",
            &body,
            payment.amount.clone(),
        )
        .await
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        let password = config.secret("api_password")?;
        let public_key = config.require("public_key")?;
        let payload = request.json(&config.name)?;
        let received =
            text(&payload, "/signature").ok_or_else(|| Error::missing_signature(&config.name))?;
        let order = payload
            .get("order")
            .ok_or_else(|| Error::decode(&config.name, "the callback has no `order`"))?;
        let timestamp = first_text(&payload, &["/timeStamp", "/timestamp"]).unwrap_or_default();
        let expected = hmac_sha256_base64(
            password.expose().as_bytes(),
            callback_string(public_key, order, &timestamp).as_bytes(),
        );
        if !exact_eq(&expected, &received) {
            return Err(Error::invalid_signature(&config.name));
        }
        let (status, raw_status) = status_of(order);
        let order_id = text(order, "/orderId").unwrap_or_default();
        let mut event = WebhookEvent::new(
            &config.name,
            status,
            raw_status.clone(),
            format!("{order_id}:{raw_status}"),
        );
        event.kind = match status {
            PaymentStatus::Refunded | PaymentStatus::PartiallyRefunded => WebhookKind::Refund,
            PaymentStatus::Voided => WebhookKind::Void,
            _ => WebhookKind::Payment,
        };
        event.reference = text(order, "/merchantReferenceId");
        event.transaction_id = Some(order_id).filter(|id| !id.is_empty());
        event.amount = if event.kind == WebhookKind::Refund {
            order
                .get("totalRefundedAmount")
                .and_then(|v| {
                    Money::from_json_major(v, money_of(order).map_or(Currency::EGP, |m| m.currency))
                        .ok()
                })
                .filter(|money| money.minor > 0)
                .or_else(|| money_of(order))
        } else {
            money_of(order)
        };
        event.method = method_of(order);
        event.raw = crate::secret::redacted(&payload, &config.secret_values());
        Ok(event)
    }
}

impl Geidea {
    async fn operate(
        &self,
        config: &DriverConfig,
        path: &str,
        body: &Value,
        amount: Money,
    ) -> Result<OperationResult> {
        let http = Http::new(config);
        let response = http
            .post_json(&format!("{}{path}", api(config)), &basic(config)?, body)
            .await?;
        let response = ensure_ok(&http, response)?;
        Ok(OperationResult {
            status: OperationStatus::Succeeded,
            provider_id: first_text(&response.body, &["/order/orderId", "/orderId"]),
            amount,
            raw: http.redact(&response.body),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn order() -> Value {
        json!({
            "orderId": "ord-1",
            "amount": 1850,
            "currency": "EGP",
            "status": "Success",
            "detailedStatus": "Paid",
            "merchantReferenceId": "pay_g1",
            "paymentMethod": {"type": "Card", "brand": "Visa"}
        })
    }

    #[test]
    fn strings_to_sign_follow_the_reference_implementation() {
        assert_eq!(
            callback_string("pk", &order(), "1/2/2025 3:04:05 PM"),
            "pk1850.00EGPord-1Successpay_g11/2/2025 3:04:05 PM"
        );
        assert_eq!(
            session_signature("pw", "pk", "10.00", "EGP", "pay_1", "t"),
            hmac_sha256_base64(b"pw", b"pk10.00EGPpay_1t")
        );
        let stamp = timestamp();
        assert!(stamp.ends_with("AM") || stamp.ends_with("PM"), "{stamp}");
    }

    /// Values computed by running Geidea's own plugins: WooCommerce `generateSignature` for the
    /// session request, Magento `checkSignature` for the callback fixture. Keys are made up.
    #[test]
    fn official_plugin_vectors() {
        let public_key = "a087f4ca-9890-407b-9c2f-7630836cc020";
        let password = "df0fc687-783b-4058-af63-9e876444b357";
        assert_eq!(
            session_signature(
                password,
                public_key,
                "1850.00",
                "EGP",
                "pay_1",
                "2/21/2024 5:16:48 AM"
            ),
            "VP51l7jADYhk8JdGZCgwoPIAX2V3soTQfLsNEe3WeZs="
        );
        let payload: Value =
            serde_json::from_str(include_str!("../../fixtures/geidea/webhook_paid.json")).unwrap();
        let timestamp = text(&payload, "/timeStamp").unwrap();
        let message = callback_string(public_key, &payload["order"], &timestamp);
        assert_eq!(
            hmac_sha256_base64(password.as_bytes(), message.as_bytes()),
            "Z2/2tPy2ZScRBbQ1Grjtv5EIAuaVvoeM0icGL6jGX6g="
        );
    }

    #[test]
    fn callbacks_verify_and_fail_closed() {
        let config = DriverConfig::new("geidea")
            .credential("api_password", "pw")
            .option("public_key", "pk");
        let signature = hmac_sha256_base64(b"pw", callback_string("pk", &order(), "ts").as_bytes());
        let body = json!({"order": order(), "signature": signature, "timeStamp": "ts"});
        let event = Geidea
            .parse_webhook(
                &config,
                &IncomingRequest::post(body.to_string().into_bytes()),
            )
            .unwrap();
        assert_eq!(event.status, PaymentStatus::Paid);
        assert_eq!(event.reference.as_deref(), Some("pay_g1"));
        assert_eq!(event.transaction_id.as_deref(), Some("ord-1"));
        assert_eq!(event.amount, Some(Money::egp(185_000)));
        assert_eq!(event.method, Some(PaymentMethod::Card));

        let mut forged = body.clone();
        forged["order"]["amount"] = json!(1);
        assert!(matches!(
            Geidea.parse_webhook(
                &config,
                &IncomingRequest::post(forged.to_string().into_bytes())
            ),
            Err(Error::InvalidSignature { .. })
        ));
        let unsigned = json!({"order": order(), "timeStamp": "ts"});
        assert!(matches!(
            Geidea.parse_webhook(
                &config,
                &IncomingRequest::post(unsigned.to_string().into_bytes())
            ),
            Err(Error::MissingSignature { .. })
        ));
    }

    #[test]
    fn statuses() {
        let mut o = order();
        o["detailedStatus"] = json!("Paid");
        o["status"] = json!("Failed");
        assert_eq!(status_of(&o).0, PaymentStatus::Pending);
        o["detailedStatus"] = json!("Declined");
        assert_eq!(status_of(&o).0, PaymentStatus::Failed);
        o["detailedStatus"] = json!("PartiallyRefunded");
        assert_eq!(status_of(&o).0, PaymentStatus::PartiallyRefunded);
        o["detailedStatus"] = json!("Authorized");
        assert_eq!(status_of(&o).0, PaymentStatus::Authorized);
    }
}
