//! OPay Egypt: the cashier (hosted checkout), payment status, refunds and signed callbacks.
//!
//! Credentials: `secret_key` (signs status/refund calls and callbacks). Options: `public_key`,
//! `merchant_id`, `base_url` (`https://sandboxapi.opaycheckout.com` /
//! `https://api.opaycheckout.com`), `refund_path`, `country` (`EG`).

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
use crate::method::{BnplProvider, PaymentMethod, WalletProvider};
use crate::money::{Currency, Money};
use crate::signature::{hex_eq, hmac_sha3_512_hex, hmac_sha512_hex};
use crate::status::PaymentStatus;

fn base(config: &DriverConfig) -> String {
    config.base_url(
        "https://sandboxapi.opaycheckout.com",
        "https://api.opaycheckout.com",
    )
}

fn country(config: &DriverConfig) -> String {
    config.get("country").unwrap_or("EG").to_owned()
}

/// The string a callback is signed over.
#[must_use]
pub fn callback_string(payload: &Value) -> String {
    let field = |key: &str| payload.get(key).map(value_text).unwrap_or_default();
    let refunded = match payload.get("refunded") {
        Some(Value::Bool(true)) => "t",
        Some(Value::String(text)) if text == "true" || text == "t" => "t",
        _ => "f",
    };
    format!(
        "{{Amount:\"{}\",Currency:\"{}\",Reference:\"{}\",Refunded:{refunded},Status:\"{}\",Timestamp:\"{}\",Token:\"{}\",TransactionID:\"{}\"}}",
        field("amount"),
        field("currency"),
        field("reference"),
        field("status"),
        field("timestamp"),
        field("token"),
        field("transactionId"),
    )
}

/// Normalise an OPay status.
#[must_use]
pub fn status_of(raw: &str) -> PaymentStatus {
    match raw.to_ascii_uppercase().as_str() {
        "SUCCESS" => PaymentStatus::Paid,
        "FAIL" | "FAILED" => PaymentStatus::Failed,
        "CLOSE" | "CLOSED" => PaymentStatus::Expired,
        "CANCEL" | "CANCELLED" => PaymentStatus::Cancelled,
        _ => PaymentStatus::Pending,
    }
}

fn pay_method(method: &PaymentMethod) -> Option<&'static str> {
    Some(match method {
        PaymentMethod::Card | PaymentMethod::Meeza => "BankCard",
        PaymentMethod::FawryReference | PaymentMethod::Kiosk { .. } => "ReferenceCode",
        PaymentMethod::Bnpl {
            provider: BnplProvider::Valu,
        } => "VALU",
        PaymentMethod::Bnpl {
            provider: BnplProvider::Shahry,
        } => "Shahry",
        PaymentMethod::Wallet {
            provider: WalletProvider::VodafoneCash,
        } => "VodafoneCash",
        PaymentMethod::Wallet { .. } => "MWALLET",
        PaymentMethod::BankInstallments => "BankInstallment",
        _ => return None,
    })
}

fn method_of(instrument: &str) -> PaymentMethod {
    match instrument.to_ascii_uppercase().as_str() {
        "BANKCARD" | "CARD" => PaymentMethod::Card,
        "REFERENCECODE" => PaymentMethod::Kiosk {
            network: crate::method::KioskNetwork::Any,
        },
        "VALU" => PaymentMethod::VALU,
        "SHAHRY" => PaymentMethod::Bnpl {
            provider: BnplProvider::Shahry,
        },
        "VODAFONECASH" => PaymentMethod::VODAFONE_CASH,
        "MWALLET" | "BALANCEPAYMENT" => PaymentMethod::Wallet {
            provider: WalletProvider::Any,
        },
        "BANKINSTALLMENT" => PaymentMethod::BankInstallments,
        other => PaymentMethod::other(other.to_ascii_lowercase()),
    }
}

fn error_fields(body: &Value) -> (Option<String>, Option<String>) {
    (
        first_text(body, &["/code"]),
        first_text(body, &["/message"]),
    )
}

fn ensure_ok(http: &Http<'_>, response: HttpResponse) -> Result<HttpResponse> {
    let response = http.ensure(response, error_fields)?;
    if text(&response.body, "/code").is_some_and(|code| code != "00000") {
        return Err(http.provider_error(&response, error_fields));
    }
    Ok(response)
}

fn amount_of(value: &Value) -> Option<Money> {
    let total = match value.get("total")? {
        Value::Number(n) => n.as_i64()?,
        Value::String(s) => s.parse().ok()?,
        _ => return None,
    };
    let currency = text(value, "/currency")
        .and_then(|code| Currency::new(&code).ok())
        .unwrap_or(Currency::EGP);
    Some(Money::new(total, currency))
}

/// `value` with every object's keys in alphabetical order, at every depth. OPay signs the
/// request JSON "sorted according to the alphabetical order of the request keys".
#[must_use]
pub fn sorted(value: &Value) -> Value {
    match value {
        Value::Object(map) => {
            let mut keys: Vec<&String> = map.keys().collect();
            keys.sort();
            Value::Object(
                keys.into_iter()
                    .map(|key| (key.clone(), sorted(&map[key])))
                    .collect(),
            )
        }
        Value::Array(items) => Value::Array(items.iter().map(sorted).collect()),
        other => other.clone(),
    }
}

async fn signed_post<'a>(
    config: &'a DriverConfig,
    path: &str,
    body: &Value,
    read_only: bool,
) -> Result<(Http<'a>, HttpResponse)> {
    let secret = config.secret("secret_key")?;
    let merchant = config.require("merchant_id")?;
    let raw = serde_json::to_string(&sorted(body))
        .map_err(|error| Error::InvalidRequest(error.to_string()))?;
    let signature = hmac_sha512_hex(secret.expose().as_bytes(), raw.as_bytes());
    let http = Http::new(config);
    let response = http
        .post_raw_json(
            &format!("{}{path}", base(config)),
            &[
                ("Authorization", format!("Bearer {signature}")),
                ("MerchantId", merchant.to_owned()),
            ],
            raw,
            read_only,
        )
        .await?;
    Ok((http, response))
}

/// OPay.
#[derive(Debug, Clone, Copy, Default)]
pub struct OPay;

#[async_trait]
impl Gateway for OPay {
    fn name(&self) -> &'static str {
        "opay"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(
            &["secret_key"],
            &[
                "public_key",
                "merchant_id",
                "base_url",
                "refund_path",
                "country",
            ],
            &["secret_key", "public_key", "merchant_id"],
        )
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities {
            operations: vec![
                Operation::Checkout,
                Operation::Inquire,
                Operation::Refund,
                Operation::Webhook,
            ],
            methods: vec!["card", "wallet", "kiosk", "bnpl", "bank_installments"],
            signature_covers_outcome: true,
            signed_timestamp: false,
            partial_refunds: true,
            currencies: crate::gateway::CurrencyFacts::default(),
        }
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let public_key = config.require("public_key")?.to_owned();
        let merchant = config.require("merchant_id")?.to_owned();
        let return_url = request
            .return_url
            .clone()
            .ok_or_else(|| Error::InvalidRequest("OPay needs a return URL".into()))?;
        let webhook_url = request
            .webhook_url
            .clone()
            .ok_or_else(|| Error::InvalidRequest("OPay needs a callback (webhook) URL".into()))?;
        let items = request.items_or_total();
        let name = request
            .description
            .clone()
            .or_else(|| items.first().map(|item| item.name.clone()))
            .unwrap_or_else(|| request.reference.clone());
        let mut body = json!({
            "country": country(config),
            "reference": request.reference,
            "amount": {"total": request.amount.minor, "currency": request.amount.currency.code()},
            "returnUrl": return_url,
            "callbackUrl": webhook_url,
            "cancelUrl": request.option_str("cancel_url").map_or_else(|| return_url.clone(), str::to_owned),
            "expireAt": request.expires_in.map_or(30, |seconds| seconds.div_ceil(60).max(1)),
            "product": {"name": name, "description": request.description.clone().unwrap_or_else(|| name.clone())},
            "productList": items.iter().map(|item| json!({
                "productId": item.id,
                "name": item.name,
                "description": item.description.clone().unwrap_or_else(|| item.name.clone()),
                "price": item.unit_price.minor,
                "quantity": item.quantity,
            })).collect::<Vec<_>>(),
            "userInfo": {
                "userEmail": request.customer.email,
                "userId": request.customer.id.clone().unwrap_or_default(),
                "userMobile": request.customer.phone,
                "userName": request.customer.full_name(),
            },
        });
        if let Some(method) = request.primary_method().and_then(pay_method) {
            body["payMethod"] = Value::String(method.into());
        }
        let http = Http::new(config);
        let response = http
            .post_json(
                &format!("{}/api/v1/international/cashier/create", base(config)),
                &[
                    ("Authorization", format!("Bearer {public_key}")),
                    ("MerchantId", merchant),
                ],
                &body,
            )
            .await?;
        let response = ensure_ok(&http, response)?;
        let url = text(&response.body, "/data/cashierUrl")
            .ok_or_else(|| Error::decode(&config.name, "the cashier response has no cashierUrl"))?;
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: text(&response.body, "/data/orderNo"),
            status: PaymentStatus::Pending,
            action: CheckoutAction::Redirect { url },
            amount: request.amount.clone(),
            raw_request: http.redact(&body),
            raw_response: http.redact(&response.body),
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let body = json!({"country": country(config), "reference": payment.reference});
        let (http, response) =
            signed_post(config, "/api/v1/international/cashier/status", &body, true).await?;
        let response = ensure_ok(&http, response)?;
        let data = response.body.get("data").cloned().unwrap_or(Value::Null);
        let raw_status = text(&data, "/status").unwrap_or_else(|| "UNKNOWN".into());
        let mut inquiry = Inquiry::new(status_of(&raw_status), raw_status);
        inquiry.reference = text(&data, "/reference").or_else(|| Some(payment.reference.clone()));
        inquiry.provider_reference = text(&data, "/orderNo");
        inquiry.transaction_id = text(&data, "/orderNo");
        inquiry.amount = data.get("amount").and_then(amount_of);
        inquiry.raw = http.redact(&response.body);
        Ok(inquiry)
    }

    async fn refund(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        let mut body = json!({
            "country": country(config),
            "reference": request.refund_reference,
            "originalReference": payment.reference,
            // The documented request has one amount, the refund's: OPay answers with it as
            // `refundAmount`.
            "amount": {"total": request.amount.minor, "currency": request.amount.currency.code()},
        });
        if let Some(reason) = &request.reason {
            body["refundReason"] = Value::String(reason.clone());
        }
        let path = config
            .get("refund_path")
            .unwrap_or("/api/v1/international/payment/refund/create")
            .to_owned();
        let (http, response) = signed_post(config, &path, &body, false).await?;
        let response = ensure_ok(&http, response)?;
        let status = match text(&response.body, "/data/orderStatus")
            .unwrap_or_default()
            .to_ascii_uppercase()
            .as_str()
        {
            "SUCCESS" => OperationStatus::Succeeded,
            "FAIL" | "FAILED" | "CLOSE" => OperationStatus::Failed,
            _ => OperationStatus::Pending,
        };
        Ok(OperationResult {
            status,
            provider_id: text(&response.body, "/data/orderNo"),
            amount: request.amount.clone(),
            raw: http.redact(&response.body),
        })
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        let secret = config.secret("secret_key")?;
        let body = request.json(&config.name)?;
        let received =
            text(&body, "/sha512").ok_or_else(|| Error::missing_signature(&config.name))?;
        let payload = body
            .get("payload")
            .ok_or_else(|| Error::decode(&config.name, "the callback has no `payload`"))?;
        let expected = hmac_sha3_512_hex(
            secret.expose().as_bytes(),
            callback_string(payload).as_bytes(),
        );
        if !hex_eq(&expected, &received) {
            return Err(Error::invalid_signature(&config.name));
        }
        let raw_status = text(payload, "/status").unwrap_or_default();
        // `refunded` is documented as a string ("true"/"false"); accept the boolean too, exactly
        // as `callback_string` signs it.
        let refunded = match payload.get("refunded") {
            Some(Value::Bool(true)) => true,
            Some(Value::String(text)) => text == "true" || text == "t",
            _ => false,
        };
        let status = if refunded && raw_status.eq_ignore_ascii_case("SUCCESS") {
            PaymentStatus::Refunded
        } else {
            status_of(&raw_status)
        };
        let transaction = text(payload, "/transactionId").unwrap_or_default();
        let mut event = WebhookEvent::new(
            &config.name,
            status,
            raw_status.clone(),
            format!(
                "{transaction}:{raw_status}:{}",
                if refunded { "refund" } else { "pay" }
            ),
        );
        event.kind = if refunded {
            WebhookKind::Refund
        } else {
            WebhookKind::Payment
        };
        event.reference = text(payload, "/reference");
        event.transaction_id = Some(transaction).filter(|t| !t.is_empty());
        let currency = text(payload, "/currency")
            .and_then(|code| Currency::new(&code).ok())
            .unwrap_or(Currency::EGP);
        event.amount = text(payload, "/amount")
            .and_then(|amount| amount.parse::<i64>().ok())
            .map(|minor| Money::new(minor, currency));
        event.method = text(payload, "/instrumentType").map(|m| method_of(&m));
        event.raw = crate::secret::redacted(&body, &config.secret_values());
        Ok(event)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    pub(crate) fn payload() -> Value {
        json!({
            "amount": "400",
            "channel": "Web",
            "country": "EG",
            "currency": "EGP",
            "displayedFailure": "",
            "fee": "20",
            "instrumentType": "BankCard",
            "reference": "pay_op1",
            "refunded": false,
            "status": "SUCCESS",
            "timestamp": "2020-09-21T13:18:45Z",
            "token": "200921144008250432",
            "transactionId": "200921144008250432"
        })
    }

    #[test]
    fn callback_string_matches_the_documented_format() {
        assert_eq!(
            callback_string(&payload()),
            r#"{Amount:"400",Currency:"EGP",Reference:"pay_op1",Refunded:f,Status:"SUCCESS",Timestamp:"2020-09-21T13:18:45Z",Token:"200921144008250432",TransactionID:"200921144008250432"}"#
        );
    }

    #[test]
    fn callbacks_verify_and_fail_closed() {
        let config = DriverConfig::new("opay").credential("secret_key", "opay-secret");
        let sha = hmac_sha3_512_hex(b"opay-secret", callback_string(&payload()).as_bytes());
        let body = json!({"payload": payload(), "sha512": sha, "type": "transaction-status"});
        let event = OPay
            .parse_webhook(
                &config,
                &IncomingRequest::post(body.to_string().into_bytes()),
            )
            .unwrap();
        assert_eq!(event.status, PaymentStatus::Paid);
        assert_eq!(event.amount, Some(Money::egp(400)));
        assert_eq!(event.method, Some(PaymentMethod::Card));

        let mut refunded = payload();
        refunded["refunded"] = json!(true);
        let sha = hmac_sha3_512_hex(b"opay-secret", callback_string(&refunded).as_bytes());
        let body2 = json!({"payload": refunded, "sha512": sha});
        let event = OPay
            .parse_webhook(
                &config,
                &IncomingRequest::post(body2.to_string().into_bytes()),
            )
            .unwrap();
        assert_eq!(event.kind, WebhookKind::Refund);
        assert_eq!(event.status, PaymentStatus::Refunded);

        let mut forged = body.clone();
        forged["payload"]["amount"] = json!("1");
        assert!(matches!(
            OPay.parse_webhook(
                &config,
                &IncomingRequest::post(forged.to_string().into_bytes())
            ),
            Err(Error::InvalidSignature { .. })
        ));
        let unsigned = json!({"payload": payload()});
        assert!(matches!(
            OPay.parse_webhook(
                &config,
                &IncomingRequest::post(unsigned.to_string().into_bytes())
            ),
            Err(Error::MissingSignature { .. })
        ));
    }

    #[test]
    fn callback_vector_from_the_sdk_format() {
        // The format string of OPay's Java and Go SDKs (`SignatureUtils.java`,
        // `sdk/ips/define.go`) signed with JDK `HmacSHA3-512` and the SDK's sample key.
        let key = "OPAYPRV16160617080050.388604510744898";
        assert_eq!(
            callback_string(&payload()),
            r#"{Amount:"400",Currency:"EGP",Reference:"pay_op1",Refunded:f,Status:"SUCCESS",Timestamp:"2020-09-21T13:18:45Z",Token:"200921144008250432",TransactionID:"200921144008250432"}"#
        );
        assert_eq!(
            hmac_sha3_512_hex(key.as_bytes(), callback_string(&payload()).as_bytes()),
            "f70c2f4a0a3c35757780cdc5a2cc8af52e07da1a9ccc0bc9a0586b6723186525b341452988a1e4f0b8340aeb5d662ff6172374e1d550baeacb1207c5346e14d2"
        );
    }

    #[test]
    fn string_refunded_callbacks_are_refunds() {
        let config = DriverConfig::new("opay").credential("secret_key", "opay-secret");
        let mut inner = payload();
        inner["refunded"] = json!("true");
        let sha = hmac_sha3_512_hex(b"opay-secret", callback_string(&inner).as_bytes());
        let body = json!({"payload": inner, "sha512": sha, "type": "transaction-status"});
        let event = OPay
            .parse_webhook(
                &config,
                &IncomingRequest::post(body.to_string().into_bytes()),
            )
            .unwrap();
        assert_eq!(event.kind, WebhookKind::Refund);
        assert_eq!(event.status, PaymentStatus::Refunded);
    }

    #[test]
    fn signed_bodies_are_sorted_at_every_depth() {
        let body =
            json!({"reference": "r", "country": "EG", "amount": {"total": 1, "currency": "EGP"}});
        assert_eq!(
            serde_json::to_string(&sorted(&body)).unwrap(),
            r#"{"amount":{"currency":"EGP","total":1},"country":"EG","reference":"r"}"#
        );
    }

    #[test]
    fn statuses_and_methods() {
        assert_eq!(status_of("CLOSE"), PaymentStatus::Expired);
        assert_eq!(status_of("INITIAL"), PaymentStatus::Pending);
        assert_eq!(pay_method(&PaymentMethod::VALU), Some("VALU"));
        assert_eq!(
            pay_method(&PaymentMethod::VODAFONE_CASH),
            Some("VodafoneCash")
        );
        assert_eq!(pay_method(&PaymentMethod::ApplePay), None);
    }
}
