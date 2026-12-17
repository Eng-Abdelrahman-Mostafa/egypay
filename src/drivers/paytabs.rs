//! PayTabs (Egypt region): the hosted payment page, transaction query, refund, void and capture
//! through follow-up transactions, signed IPNs and signed returns.
//!
//! Credentials: `server_key`. Options: `profile_id`, `base_url`
//! (`https://secure-egypt.paytabs.com`; other regions have their own hosts).
//!
//! PayTabs has no separate sandbox host: test profiles are created in the merchant dashboard.

use std::collections::BTreeMap;

use async_trait::async_trait;
use serde_json::{Value, json};

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest};
use crate::config::DriverConfig;
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, ConfigKeys, Gateway, IncomingRequest, Inquiry, OperationResult, OperationStatus,
    PaymentRef, RefundRequest, ReturnOutcome, WebhookEvent, WebhookKind,
};
use crate::http::{Http, HttpResponse, first_text, text};
use crate::method::{PaymentMethod, WalletProvider};
use crate::money::{Currency, Money};
use crate::signature::{hex_eq, hmac_sha256_hex, php_urlencode};
use crate::status::PaymentStatus;

/// The IPN signature header.
pub const SIGNATURE_HEADER: &str = "signature";

const HOST: &str = "https://secure-egypt.paytabs.com";

fn base(config: &DriverConfig) -> String {
    config.base_url(HOST, HOST)
}

/// The string a return POST is signed over: every non-empty field but `signature`, sorted by
/// key, encoded like PHP's `http_build_query`.
#[must_use]
pub fn return_string(fields: &BTreeMap<String, String>) -> String {
    fields
        .iter()
        .filter(|(key, value)| key.as_str() != "signature" && !value.is_empty())
        .map(|(key, value)| format!("{}={}", php_urlencode(key), php_urlencode(value)))
        .collect::<Vec<_>>()
        .join("&")
}

/// Normalise a `payment_result.response_status` for a transaction type.
#[must_use]
pub fn status_of(response_status: &str, tran_type: &str) -> PaymentStatus {
    let kind = tran_type.to_ascii_lowercase();
    match response_status.to_ascii_uppercase().as_str() {
        "A" if kind == "refund" => PaymentStatus::Refunded,
        "A" if kind == "void" || kind == "release" => PaymentStatus::Voided,
        "A" if kind == "auth" => PaymentStatus::Authorized,
        "A" => PaymentStatus::Paid,
        "H" | "P" => PaymentStatus::Pending,
        "V" => PaymentStatus::Voided,
        "X" => PaymentStatus::Expired,
        "C" => PaymentStatus::Cancelled,
        _ => PaymentStatus::Failed,
    }
}

fn method_of(info: &Value) -> Option<PaymentMethod> {
    let method = first_text(info, &["/payment_method", "/card_scheme"])?.to_ascii_lowercase();
    Some(if method.contains("meeza") {
        PaymentMethod::Meeza
    } else if method.contains("valu") {
        PaymentMethod::VALU
    } else if method.contains("aman") {
        PaymentMethod::AMAN
    } else if method.contains("apple") {
        PaymentMethod::ApplePay
    } else if method.contains("wallet") {
        PaymentMethod::Wallet {
            provider: WalletProvider::Any,
        }
    } else if ["visa", "mastercard", "card", "mada", "amex"]
        .iter()
        .any(|m| method.contains(m))
    {
        PaymentMethod::Card
    } else {
        PaymentMethod::other(method)
    })
}

fn payment_methods(methods: &[PaymentMethod]) -> Vec<String> {
    methods
        .iter()
        .filter_map(|method| {
            Some(match method {
                PaymentMethod::Card => "creditcard".to_owned(),
                PaymentMethod::Meeza => "meezaqr".to_owned(),
                PaymentMethod::Bnpl { .. } => "valu".to_owned(),
                PaymentMethod::Kiosk { .. } => "aman".to_owned(),
                PaymentMethod::ApplePay => "applepay".to_owned(),
                PaymentMethod::Other { value } => value.clone(),
                _ => return None,
            })
        })
        .collect()
}

fn money_of(body: &Value) -> Option<Money> {
    let currency = first_text(body, &["/cart_currency", "/tran_currency"])
        .and_then(|code| Currency::new(&code).ok())
        .unwrap_or(Currency::EGP);
    Money::from_json_major(
        body.get("cart_amount").or_else(|| body.get("tran_total"))?,
        currency,
    )
    .ok()
}

fn error_fields(body: &Value) -> (Option<String>, Option<String>) {
    (
        first_text(body, &["/code", "/payment_result/response_code"]),
        first_text(body, &["/message", "/payment_result/response_message"]),
    )
}

fn auth(config: &DriverConfig) -> Result<Vec<(&'static str, String)>> {
    Ok(vec![(
        "Authorization",
        config.secret("server_key")?.expose().to_owned(),
    )])
}

fn profile(config: &DriverConfig) -> Result<Value> {
    let id = config.require("profile_id")?;
    Ok(id
        .parse::<i64>()
        .map_or_else(|_| Value::String(id.to_owned()), Value::from))
}

/// PayTabs.
#[derive(Debug, Clone, Copy, Default)]
pub struct PayTabs;

#[async_trait]
impl Gateway for PayTabs {
    fn name(&self) -> &'static str {
        "paytabs"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(
            &["server_key"],
            &["profile_id", "base_url"],
            &["server_key", "profile_id"],
        )
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities {
            operations: vec![
                Operation::Checkout,
                Operation::Inquire,
                Operation::Refund,
                Operation::Void,
                Operation::Capture,
                Operation::Webhook,
                Operation::Return,
            ],
            methods: vec!["card", "meeza", "bnpl", "kiosk", "apple_pay"],
            signature_covers_outcome: true,
            signed_timestamp: false,
            partial_refunds: true,
        }
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let headers = auth(config)?;
        let amount: Value = serde_json::from_str(&request.amount.to_decimal_string())
            .map_err(|error| Error::InvalidRequest(error.to_string()))?;
        let customer = &request.customer;
        let mut body = json!({
            "profile_id": profile(config)?,
            "tran_type": if request.option_str("capture") == Some("manual") { "auth" } else { "sale" },
            "tran_class": "ecom",
            "cart_id": request.reference,
            "cart_description": request.description.clone().unwrap_or_else(|| request.reference.clone()),
            "cart_currency": request.amount.currency.code(),
            "cart_amount": amount,
            "paypage_lang": request.language.code(),
            "hide_shipping": true,
            "customer_details": {
                "name": customer.full_name(),
                "email": customer.email,
                "phone": customer.phone,
                "street1": customer.street.clone().unwrap_or_else(|| "NA".into()),
                "city": customer.city.clone().unwrap_or_else(|| "Cairo".into()),
                "state": "C",
                "country": customer.country.clone().unwrap_or_else(|| "EG".into()),
            },
        });
        if let Some(url) = &request.webhook_url {
            body["callback"] = Value::String(url.clone());
        }
        if let Some(url) = &request.return_url {
            body["return"] = Value::String(url.clone());
        }
        let methods = payment_methods(&request.methods);
        if !methods.is_empty() {
            body["payment_methods"] = json!(methods);
        }
        let http = Http::new(config);
        let response = http
            .post_json(
                &format!("{}/payment/request", base(config)),
                &headers,
                &body,
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let url = text(&response.body, "/redirect_url")
            .ok_or_else(|| Error::decode(&config.name, "the response has no redirect_url"))?;
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: text(&response.body, "/tran_ref"),
            status: PaymentStatus::Pending,
            action: CheckoutAction::Redirect { url },
            amount: request.amount.clone(),
            raw_request: http.redact(&body),
            raw_response: http.redact(&response.body),
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let mut body = json!({"profile_id": profile(config)?});
        match &payment.provider_reference {
            Some(tran_ref) => body["tran_ref"] = Value::String(tran_ref.clone()),
            None => body["cart_id"] = Value::String(payment.reference.clone()),
        }
        let http = Http::new(config);
        let response = http
            .post_json_read_only(
                &format!("{}/payment/query", base(config)),
                &auth(config)?,
                &body,
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        // A cart_id query answers with a list; take the latest transaction.
        let transaction = match &response.body {
            Value::Array(list) => list.last().cloned().unwrap_or(Value::Null),
            other => other.clone(),
        };
        let response_status =
            text(&transaction, "/payment_result/response_status").unwrap_or_default();
        let tran_type = text(&transaction, "/tran_type").unwrap_or_else(|| "sale".into());
        let mut inquiry = Inquiry::new(
            if response_status.is_empty() {
                PaymentStatus::Pending
            } else {
                status_of(&response_status, &tran_type)
            },
            format!("{tran_type}:{response_status}"),
        );
        inquiry.reference =
            text(&transaction, "/cart_id").or_else(|| Some(payment.reference.clone()));
        inquiry.provider_reference = text(&transaction, "/tran_ref");
        inquiry.transaction_id = text(&transaction, "/tran_ref");
        inquiry.amount = money_of(&transaction);
        inquiry.method = transaction.get("payment_info").and_then(method_of);
        inquiry.raw = http.redact(&response.body);
        Ok(inquiry)
    }

    async fn refund(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        self.follow_up(
            config,
            payment,
            "refund",
            &request.amount,
            request.reason.as_deref(),
            &request.refund_reference,
        )
        .await
    }

    async fn void(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<OperationResult> {
        self.follow_up(
            config,
            payment,
            "void",
            &payment.amount,
            None,
            &payment.reference,
        )
        .await
    }

    async fn capture(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        amount: &Money,
    ) -> Result<OperationResult> {
        self.follow_up(config, payment, "capture", amount, None, &payment.reference)
            .await
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        let key = config.secret("server_key")?;
        let received = request
            .header_value(SIGNATURE_HEADER)
            .ok_or_else(|| Error::missing_signature(&config.name))?;
        if !hex_eq(
            &hmac_sha256_hex(key.expose().as_bytes(), &request.body),
            received,
        ) {
            return Err(Error::invalid_signature(&config.name));
        }
        let body = request.json(&config.name)?;
        let response_status = text(&body, "/payment_result/response_status").unwrap_or_default();
        let tran_type = text(&body, "/tran_type").unwrap_or_else(|| "sale".into());
        let status = status_of(&response_status, &tran_type);
        let tran_ref = text(&body, "/tran_ref").unwrap_or_default();
        let lower = tran_type.to_ascii_lowercase();
        let succeeded = response_status.eq_ignore_ascii_case("A");
        // A declined refund or void says nothing new about the payment.
        let (kind, status) = match lower.as_str() {
            "refund" => (
                WebhookKind::Refund,
                if succeeded {
                    status
                } else {
                    PaymentStatus::Paid
                },
            ),
            "void" | "release" => (
                WebhookKind::Void,
                if succeeded {
                    status
                } else {
                    PaymentStatus::Paid
                },
            ),
            _ => (WebhookKind::Payment, status),
        };
        let mut event = WebhookEvent::new(
            &config.name,
            status,
            format!("{tran_type}:{response_status}"),
            format!("{tran_ref}:{response_status}"),
        );
        event.kind = kind;
        event.reference = text(&body, "/cart_id");
        event.provider_reference = text(&body, "/previous_tran_ref")
            .filter(|_| kind != WebhookKind::Payment)
            .or_else(|| Some(tran_ref.clone()));
        event.transaction_id = Some(tran_ref).filter(|t| !t.is_empty());
        event.amount = money_of(&body);
        event.method = body.get("payment_info").and_then(method_of);
        event.raw = crate::secret::redacted(&body, &config.secret_values());
        Ok(event)
    }

    fn verify_return(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<ReturnOutcome> {
        let key = config.secret("server_key")?;
        let fields = request.fields();
        let received = fields
            .get("signature")
            .cloned()
            .ok_or_else(|| Error::missing_signature(&config.name))?;
        if !hex_eq(
            &hmac_sha256_hex(key.expose().as_bytes(), return_string(&fields).as_bytes()),
            &received,
        ) {
            return Err(Error::invalid_signature(&config.name));
        }
        Ok(ReturnOutcome {
            reference: fields.get("cartId").cloned(),
            provider_reference: fields.get("tranRef").cloned(),
            verified: true,
        })
    }
}

impl PayTabs {
    async fn follow_up(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        tran_type: &str,
        amount: &Money,
        reason: Option<&str>,
        cart_id: &str,
    ) -> Result<OperationResult> {
        let tran_ref = payment
            .transaction_id
            .clone()
            .or_else(|| payment.provider_reference.clone())
            .ok_or_else(|| {
                Error::InvalidRequest(format!("a PayTabs {tran_type} needs the original tran_ref"))
            })?;
        let cart_amount: Value = serde_json::from_str(&amount.to_decimal_string())
            .map_err(|error| Error::InvalidRequest(error.to_string()))?;
        let body = json!({
            "profile_id": profile(config)?,
            "tran_type": tran_type,
            "tran_class": "ecom",
            "cart_id": cart_id,
            "cart_currency": amount.currency.code(),
            "cart_amount": cart_amount,
            "cart_description": reason.unwrap_or(tran_type),
            "tran_ref": tran_ref,
        });
        let http = Http::new(config);
        let response: HttpResponse = http
            .post_json(
                &format!("{}/payment/request", base(config)),
                &auth(config)?,
                &body,
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let status = match text(&response.body, "/payment_result/response_status")
            .unwrap_or_default()
            .as_str()
        {
            "A" => OperationStatus::Succeeded,
            "H" | "P" => OperationStatus::Pending,
            _ => OperationStatus::Failed,
        };
        Ok(OperationResult {
            status,
            provider_id: text(&response.body, "/tran_ref"),
            amount: amount.clone(),
            raw: http.redact(&response.body),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ipn() -> Value {
        json!({
            "tran_ref": "TST2105900091714",
            "cart_id": "pay_pt1",
            "cart_currency": "EGP",
            "cart_amount": "120.50",
            "tran_type": "Sale",
            "payment_result": {"response_status": "A", "response_code": "G96376", "response_message": "Authorised"},
            "payment_info": {"payment_method": "Visa", "card_scheme": "Visa"}
        })
    }

    #[test]
    fn ipns_are_signed_over_the_raw_body() {
        let config = DriverConfig::new("paytabs").credential("server_key", "SK");
        let body = ipn().to_string();
        let signature = hmac_sha256_hex(b"SK", body.as_bytes());
        let request = IncomingRequest::post(body.clone().into_bytes())
            .header(SIGNATURE_HEADER, signature.clone());
        let event = PayTabs.parse_webhook(&config, &request).unwrap();
        assert_eq!(event.status, PaymentStatus::Paid);
        assert_eq!(event.amount, Some(Money::egp(12_050)));
        assert_eq!(event.reference.as_deref(), Some("pay_pt1"));
        assert_eq!(event.method, Some(PaymentMethod::Card));

        // Re-serialising the same JSON differently must not verify: the bytes are signed.
        let pretty = serde_json::to_string_pretty(&ipn()).unwrap();
        let request =
            IncomingRequest::post(pretty.into_bytes()).header(SIGNATURE_HEADER, signature);
        assert!(matches!(
            PayTabs.parse_webhook(&config, &request),
            Err(Error::InvalidSignature { .. })
        ));
        assert!(matches!(
            PayTabs.parse_webhook(&config, &IncomingRequest::post(body.into_bytes())),
            Err(Error::MissingSignature { .. })
        ));
    }

    #[test]
    fn returns_sort_drop_empty_and_encode_like_php() {
        let config = DriverConfig::new("paytabs").credential("server_key", "SK");
        let fields: BTreeMap<String, String> = [
            ("tranRef", "TST1"),
            ("respMessage", "Authorised ok"),
            ("cartId", "pay_pt1"),
            ("respStatus", "A"),
            ("token", ""),
        ]
        .into_iter()
        .map(|(k, v)| (k.to_owned(), v.to_owned()))
        .collect();
        assert_eq!(
            return_string(&fields),
            "cartId=pay_pt1&respMessage=Authorised+ok&respStatus=A&tranRef=TST1"
        );
        let signature = hmac_sha256_hex(b"SK", return_string(&fields).as_bytes());
        let body = format!(
            "tranRef=TST1&respMessage=Authorised+ok&cartId=pay_pt1&respStatus=A&token=&signature={signature}"
        );
        let request = IncomingRequest::post(body.clone().into_bytes())
            .header("content-type", "application/x-www-form-urlencoded");
        let outcome = PayTabs.verify_return(&config, &request).unwrap();
        assert!(outcome.verified);
        assert_eq!(outcome.reference.as_deref(), Some("pay_pt1"));
        let forged = body.replace("respStatus=A", "respStatus=D");
        let request = IncomingRequest::post(forged.into_bytes())
            .header("content-type", "application/x-www-form-urlencoded");
        assert!(PayTabs.verify_return(&config, &request).is_err());
    }

    #[test]
    fn statuses() {
        assert_eq!(status_of("A", "Refund"), PaymentStatus::Refunded);
        assert_eq!(status_of("A", "Auth"), PaymentStatus::Authorized);
        assert_eq!(status_of("D", "Sale"), PaymentStatus::Failed);
        assert_eq!(status_of("H", "Sale"), PaymentStatus::Pending);
    }
}
