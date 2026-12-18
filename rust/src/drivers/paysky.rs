//! PaySky OMNI gateway: the PayForm Plus lightbox (there is no server-side create call),
//! signed server notifications and the FilterTransactions data service.
//!
//! Credentials: `secret_key` (hex). Options: `merchant_id`, `terminal_id`, `script_url`,
//! `inquiry_url`.
//!
//! The notification signature covers the amount, currency, merchant and terminal but **not** the
//! outcome (`ActionCode`) or your reference, so [`Capabilities::signature_covers_outcome`] is
//! `false` and the webhook pipeline confirms with an inquiry before settling. PaySky has no public
//! refund or void API.

use std::collections::BTreeMap;

use async_trait::async_trait;
use serde_json::{Map, Value, json};

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest};
use crate::config::DriverConfig;
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, ConfigKeys, Gateway, IncomingRequest, Inquiry, PaymentRef, WebhookAck,
    WebhookEvent, WebhookKind, value_text,
};
use crate::http::{Http, first_text, text};
use crate::method::{PaymentMethod, WalletProvider};
use crate::money::{Currency, Money};
use crate::signature::{hex_eq, hmac_sha256};
use crate::status::PaymentStatus;

/// The fields a server notification's `SecureHash` covers.
pub const NOTIFICATION_FIELDS: [&str; 5] = [
    "Amount",
    "Currency",
    "DateTimeLocalTrxn",
    "MerchantId",
    "TerminalId",
];

/// `UPPER(hex(HMAC_SHA256(hex_decode(secret), "k1=v1&k2=v2…")))` with the fields sorted by name.
///
/// # Errors
///
/// [`Error::Config`] when the secret isn't hex.
pub fn secure_hash(secret_hex: &str, fields: &BTreeMap<String, String>) -> Result<String> {
    let key = hex::decode(secret_hex.trim())
        .map_err(|_| Error::Config("the PaySky secret_key must be hex".into()))?;
    let message = fields
        .iter()
        .map(|(key, value)| format!("{key}={value}"))
        .collect::<Vec<_>>()
        .join("&");
    Ok(hex::encode_upper(hmac_sha256(&key, message.as_bytes())))
}

fn script_url(config: &DriverConfig) -> String {
    config.get("script_url").map_or_else(
        || {
            if config.mode.is_live() {
                "https://cube.paysky.io:6006/js/LightBox.js".to_owned()
            } else {
                "https://grey.paysky.io:9006/invchost/JS/LightBox.js".to_owned()
            }
        },
        str::to_owned,
    )
}

fn inquiry_url(config: &DriverConfig) -> String {
    config.get("inquiry_url").map_or_else(
        || {
            if config.mode.is_live() {
                "https://cube.paysky.io/cube/paylink.svc/api/FilterTransactions".to_owned()
            } else {
                "https://grey.paysky.io/cube/paylink.svc/api/FilterTransactions".to_owned()
            }
        },
        str::to_owned,
    )
}

fn now(format: &str) -> String {
    crate::now().strftime(format).to_string()
}

fn currency_of(code: Option<String>) -> Currency {
    code.and_then(|code| {
        code.parse::<u16>()
            .ok()
            .and_then(Currency::from_numeric)
            .or_else(|| Currency::new(&code).ok())
    })
    .unwrap_or(Currency::EGP)
}

fn method_of(paid_through: &str) -> PaymentMethod {
    match paid_through.to_ascii_lowercase().as_str() {
        "card" => PaymentMethod::Card,
        "tahweel" | "wallet" => PaymentMethod::Wallet {
            provider: WalletProvider::Any,
        },
        "mvisa" | "qr" => PaymentMethod::Meeza,
        other => PaymentMethod::other(other),
    }
}

/// PaySky.
#[derive(Debug, Clone, Copy, Default)]
pub struct PaySky;

#[async_trait]
impl Gateway for PaySky {
    fn name(&self) -> &'static str {
        "paysky"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(
            &["secret_key"],
            &["merchant_id", "terminal_id", "script_url", "inquiry_url"],
            &["secret_key", "merchant_id", "terminal_id"],
        )
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities {
            operations: vec![Operation::Checkout, Operation::Inquire, Operation::Webhook],
            methods: vec!["card", "wallet", "meeza"],
            signature_covers_outcome: false,
            signed_timestamp: false,
            partial_refunds: false,
            currencies: crate::gateway::CurrencyFacts::default(),
        }
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let secret = config.secret("secret_key")?;
        let merchant = config.require("merchant_id")?.to_owned();
        let terminal = config.require("terminal_id")?.to_owned();
        let when = now("%Y%m%d%H%M");
        let amount = request.amount.minor.to_string();
        let fields: BTreeMap<String, String> = [
            ("Amount", amount.clone()),
            ("DateTimeLocalTrxn", when.clone()),
            ("MerchantId", merchant.clone()),
            ("MerchantReference", request.reference.clone()),
            ("TerminalId", terminal.clone()),
        ]
        .into_iter()
        .map(|(k, v)| (k.to_owned(), v))
        .collect();
        let hash = secure_hash(secret.expose(), &fields)?;
        let mut params = Map::new();
        params.insert("MID".into(), Value::String(merchant));
        params.insert("TID".into(), Value::String(terminal));
        params.insert("AmountTrxn".into(), Value::String(amount));
        params.insert(
            "MerchantReference".into(),
            Value::String(request.reference.clone()),
        );
        params.insert("TrxDateTime".into(), Value::String(when));
        params.insert("SecureHash".into(), Value::String(hash));
        let raw = Value::Object(params.clone());
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: None,
            status: PaymentStatus::Pending,
            action: CheckoutAction::Lightbox {
                script_url: script_url(config),
                params,
            },
            amount: request.amount.clone(),
            raw_request: crate::secret::redacted(&raw, &config.secret_values()),
            raw_response: Value::Null,
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let secret = config.secret("secret_key")?;
        let merchant = config.require("merchant_id")?.to_owned();
        let terminal = config.require("terminal_id")?.to_owned();
        let when = now("%y%m%d%H%M%S");
        let fields: BTreeMap<String, String> = [
            ("DateTimeLocalTrxn", when.clone()),
            ("MerchantId", merchant.clone()),
            ("TerminalId", terminal.clone()),
        ]
        .into_iter()
        .map(|(k, v)| (k.to_owned(), v))
        .collect();
        let body = json!({
            "MerchantReference": payment.reference,
            "TerminalId": terminal,
            "MerchantId": merchant,
            "DisplayLength": "10",
            "DisplayStart": "0",
            "DateTimeLocalTrxn": when,
            "SecureHash": secure_hash(secret.expose(), &fields)?,
        });
        let http = Http::new(config);
        let response = http
            .post_json_read_only(&inquiry_url(config), &[], &body)
            .await?;
        let response = http.ensure(response, |body| (None, first_text(body, &["/Message"])))?;
        if response.body.get("Success").and_then(Value::as_bool) == Some(false) {
            return Err(
                http.provider_error(&response, |body| (None, first_text(body, &["/Message"])))
            );
        }
        let transactions: Vec<&Value> = response
            .body
            .get("Transactions")
            .and_then(Value::as_array)
            .into_iter()
            .flatten()
            .flat_map(|day| {
                day.get("DateTransactions")
                    .and_then(Value::as_array)
                    .map_or_else(|| vec![day], |list| list.iter().collect())
            })
            .filter(|transaction| {
                text(transaction, "/MerchantReference").as_deref()
                    == Some(payment.reference.as_str())
            })
            .collect();
        let approved = transactions
            .iter()
            .find(|t| text(t, "/Status").is_some_and(|s| s.eq_ignore_ascii_case("approved")));
        let mut inquiry = match approved.or(transactions.first()) {
            Some(transaction) => {
                let status_text = text(transaction, "/Status").unwrap_or_default();
                let kind = text(transaction, "/TransType")
                    .unwrap_or_default()
                    .to_ascii_lowercase();
                let status = if !status_text.eq_ignore_ascii_case("approved") {
                    PaymentStatus::Failed
                } else if kind.contains("refund") {
                    PaymentStatus::Refunded
                } else if kind.contains("void") || kind.contains("reverse") {
                    PaymentStatus::Voided
                } else {
                    PaymentStatus::Paid
                };
                let mut inquiry = Inquiry::new(status, format!("{status_text}:{kind}"));
                inquiry.amount = text(transaction, "/Amnt")
                    .and_then(|amount| amount.parse::<i64>().ok())
                    .map(|minor| Money::new(minor, currency_of(text(transaction, "/Currency"))));
                inquiry.transaction_id = first_text(transaction, &["/RRN", "/ReceiptNo", "/STAN"]);
                inquiry
            }
            None => Inquiry::new(PaymentStatus::Pending, "not_found"),
        };
        inquiry.reference = Some(payment.reference.clone());
        inquiry.raw = http.redact(&response.body);
        Ok(inquiry)
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        let secret = config.secret("secret_key")?;
        let fields = request.fields();
        let received = fields
            .get("SecureHash")
            .cloned()
            .filter(|hash| !hash.is_empty())
            .ok_or_else(|| Error::missing_signature(&config.name))?;
        let signed: BTreeMap<String, String> = NOTIFICATION_FIELDS
            .iter()
            .map(|key| {
                (
                    (*key).to_owned(),
                    fields.get(*key).cloned().unwrap_or_default(),
                )
            })
            .collect();
        if !hex_eq(&secure_hash(secret.expose(), &signed)?, &received) {
            return Err(Error::invalid_signature(&config.name));
        }
        // A valid notification for another merchant or terminal is not ours.
        if config
            .get("merchant_id")
            .is_some_and(|mid| fields.get("MerchantId").is_some_and(|got| got != mid))
            || config
                .get("terminal_id")
                .is_some_and(|tid| fields.get("TerminalId").is_some_and(|got| got != tid))
        {
            return Err(Error::invalid_signature(&config.name));
        }
        let action = fields.get("ActionCode").cloned().unwrap_or_default();
        let txn_type = fields.get("TxnType").cloned().unwrap_or_else(|| "1".into());
        let (kind, status) = match (action.as_str(), txn_type.as_str()) {
            ("00", "2") => (WebhookKind::Refund, PaymentStatus::Refunded),
            ("00", "3") => (WebhookKind::Void, PaymentStatus::Voided),
            ("00", "4") => (WebhookKind::Void, PaymentStatus::Paid),
            ("00", _) => (WebhookKind::Payment, PaymentStatus::Paid),
            _ => (WebhookKind::Payment, PaymentStatus::Failed),
        };
        let system =
            first_nonempty(&fields, &["SystemReference", "NetworkReference"]).unwrap_or_default();
        let mut event = WebhookEvent::new(
            &config.name,
            status,
            format!("{action}:{txn_type}"),
            format!(
                "{system}:{}:{txn_type}:{action}",
                fields.get("DateTimeLocalTrxn").cloned().unwrap_or_default()
            ),
        );
        event.kind = kind;
        event.reference = first_nonempty(&fields, &["MerchantReference"]);
        event.transaction_id = Some(system).filter(|s| !s.is_empty());
        event.amount = fields
            .get("Amount")
            .and_then(|amount| amount.parse::<i64>().ok())
            .map(|minor| Money::new(minor, currency_of(fields.get("Currency").cloned())));
        event.method = fields.get("PaidThrough").map(|m| method_of(m));
        let raw: Map<String, Value> = fields
            .into_iter()
            .map(|(k, v)| (k, Value::String(v)))
            .collect();
        event.raw = crate::secret::redacted(&Value::Object(raw), &config.secret_values());
        Ok(event)
    }

    fn webhook_ack(&self) -> WebhookAck {
        WebhookAck {
            status: 200,
            content_type: "application/json",
            body: json!({"Message": "Success", "Success": true}).to_string(),
        }
    }
}

fn first_nonempty(fields: &BTreeMap<String, String>, keys: &[&str]) -> Option<String> {
    keys.iter()
        .filter_map(|key| fields.get(*key))
        .find(|value| !value.is_empty() && value.as_str() != "null")
        .cloned()
}

/// The notification fields a test or a replay tool signs, as a JSON body with its `SecureHash`.
///
/// # Errors
///
/// [`Error::Config`] when the secret isn't hex.
pub fn signed_notification(secret_hex: &str, fields: &[(&str, &str)]) -> Result<Value> {
    let mut map: Map<String, Value> = fields
        .iter()
        .map(|(k, v)| ((*k).to_owned(), Value::String((*v).to_owned())))
        .collect();
    let signed: BTreeMap<String, String> = NOTIFICATION_FIELDS
        .iter()
        .map(|key| {
            (
                (*key).to_owned(),
                map.get(*key).map(value_text).unwrap_or_default(),
            )
        })
        .collect();
    map.insert(
        "SecureHash".into(),
        Value::String(secure_hash(secret_hex, &signed)?),
    );
    Ok(Value::Object(map))
}

#[cfg(test)]
mod tests {
    use super::*;

    const DOC_KEY: &str =
        "34376635346431302D353564662D346334652D623965302D656239653030306637323161";

    #[test]
    fn documented_notification_vector() {
        let fields: BTreeMap<String, String> = [
            ("Amount", "100"),
            ("Currency", "818"),
            ("DateTimeLocalTrxn", "20180311035022"),
            ("MerchantId", "45374"),
            ("TerminalId", "84949616"),
        ]
        .into_iter()
        .map(|(k, v)| (k.to_owned(), v.to_owned()))
        .collect();
        assert_eq!(
            secure_hash(DOC_KEY, &fields).unwrap(),
            "395A323FD7A67A7CEF2C056CF2C56262AE0EE0D2A0C0302AD129439CB6CF9DF9"
        );
        assert!(secure_hash("not hex", &fields).is_err());
    }

    #[test]
    fn notifications_verify_bind_the_merchant_and_fail_closed() {
        let config = DriverConfig::new("paysky")
            .credential("secret_key", DOC_KEY)
            .option("merchant_id", "45374")
            .option("terminal_id", "84949616");
        let body = signed_notification(
            DOC_KEY,
            &[
                ("Amount", "10000"),
                ("Currency", "818"),
                ("DateTimeLocalTrxn", "20240101120000"),
                ("MerchantId", "45374"),
                ("TerminalId", "84949616"),
                ("ActionCode", "00"),
                ("TxnType", "1"),
                ("MerchantReference", "pay_ps1"),
                ("SystemReference", "534727"),
                ("PaidThrough", "Card"),
            ],
        )
        .unwrap();
        let event = PaySky
            .parse_webhook(
                &config,
                &IncomingRequest::post(body.to_string().into_bytes()),
            )
            .unwrap();
        assert_eq!(event.status, PaymentStatus::Paid);
        assert_eq!(event.amount, Some(Money::egp(10_000)));
        assert_eq!(event.reference.as_deref(), Some("pay_ps1"));
        assert!(!PaySky.capabilities().signature_covers_outcome);

        let mut forged = body.clone();
        forged["Amount"] = json!("1");
        assert!(
            PaySky
                .parse_webhook(
                    &config,
                    &IncomingRequest::post(forged.to_string().into_bytes())
                )
                .is_err()
        );
        let mut unsigned = body.clone();
        unsigned.as_object_mut().unwrap().remove("SecureHash");
        assert!(matches!(
            PaySky.parse_webhook(
                &config,
                &IncomingRequest::post(unsigned.to_string().into_bytes())
            ),
            Err(Error::MissingSignature { .. })
        ));
        let other_terminal = config.clone().option("terminal_id", "11111111");
        assert!(
            PaySky
                .parse_webhook(
                    &other_terminal,
                    &IncomingRequest::post(body.to_string().into_bytes())
                )
                .is_err()
        );
        assert_eq!(
            PaySky.webhook_ack().body,
            r#"{"Message":"Success","Success":true}"#
        );
    }

    #[tokio::test]
    async fn checkout_returns_signed_lightbox_params() {
        let config = DriverConfig::new("paysky")
            .credential("secret_key", DOC_KEY)
            .option("merchant_id", "45374")
            .option("terminal_id", "84949616");
        let checkout = PaySky
            .checkout(
                &config,
                &CheckoutRequest::new(Money::egp(2_500)).reference("pay_ps2"),
            )
            .await
            .unwrap();
        let CheckoutAction::Lightbox { params, script_url } = &checkout.action else {
            panic!("expected a lightbox");
        };
        assert!(script_url.contains("grey.paysky.io"));
        let fields: BTreeMap<String, String> = [
            ("Amount", params["AmountTrxn"].as_str().unwrap()),
            ("DateTimeLocalTrxn", params["TrxDateTime"].as_str().unwrap()),
            ("MerchantId", "45374"),
            ("MerchantReference", "pay_ps2"),
            ("TerminalId", "84949616"),
        ]
        .into_iter()
        .map(|(k, v)| (k.to_owned(), v.to_owned()))
        .collect();
        assert_eq!(
            params["SecureHash"],
            json!(secure_hash(DOC_KEY, &fields).unwrap())
        );
        assert_eq!(params["AmountTrxn"], json!("2500"));
    }
}
