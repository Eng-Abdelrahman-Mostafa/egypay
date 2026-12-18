//! Fawaterak: `invoiceInitPay` (cards, wallets, Fawry, Meeza, Aman, Masary), invoice lookup and
//! `hashKey` webhooks.
//!
//! Credentials: `api_key` (also the "vendor key" webhooks are signed with). Options: `base_url`
//! (`https://staging.fawaterk.com` / `https://app.fawaterk.com`), `method_ids` (which Fawaterak
//! `payment_method_id` serves each method: `card=2,fawry=3,meeza=4,wallet=4,aman=…,masary=…`).
//!
//! The webhook `hashKey` covers the invoice id, key and payment method but **not** the status or
//! the amount, so [`Capabilities::signature_covers_outcome`] is `false` and the webhook pipeline
//! settles only from `getInvoiceData`. Fawaterak has no public refund or void API.

use async_trait::async_trait;
use serde_json::{Value, json};

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest};
use crate::config::DriverConfig;
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, ConfigKeys, Gateway, IncomingRequest, Inquiry, PaymentRef, WebhookEvent,
};
use crate::http::{Http, HttpResponse, first_text, text};
use crate::method::{KioskNetwork, PaymentMethod, WalletProvider};
use crate::money::{Currency, Money};
use crate::signature::{hex_eq, hmac_sha256_hex};
use crate::status::PaymentStatus;

const DEFAULT_METHOD_IDS: &str = "card=2,fawry=3,meeza=4,wallet=4";

fn base(config: &DriverConfig) -> String {
    config.base_url("https://staging.fawaterk.com", "https://app.fawaterk.com")
}

/// The string a paid webhook's `hashKey` is computed over.
#[must_use]
pub fn paid_hash_string(invoice_id: &str, invoice_key: &str, payment_method: &str) -> String {
    format!("InvoiceId={invoice_id}&InvoiceKey={invoice_key}&PaymentMethod={payment_method}")
}

/// The string a cancellation/expiry webhook's `hashKey` is computed over.
#[must_use]
pub fn expiry_hash_string(reference_id: &str, payment_method: &str) -> String {
    format!("referenceId={reference_id}&PaymentMethod={payment_method}")
}

/// The Fawaterak `payment_method_id` for a method.
///
/// # Errors
///
/// [`Error::InvalidRequest`] when `method_ids` has no id for it.
pub fn method_id(config: &DriverConfig, method: &PaymentMethod) -> Result<Value> {
    if let PaymentMethod::Other { value } = method {
        return Ok(value
            .parse::<i64>()
            .map_or_else(|_| Value::String(value.clone()), Value::from));
    }
    let key = match method {
        PaymentMethod::Card => "card",
        PaymentMethod::FawryReference => "fawry",
        PaymentMethod::Meeza => "meeza",
        PaymentMethod::Wallet { .. } => "wallet",
        PaymentMethod::Kiosk {
            network: KioskNetwork::Aman,
        } => "aman",
        PaymentMethod::Kiosk {
            network: KioskNetwork::Masary,
        } => "masary",
        PaymentMethod::Kiosk { .. } => "kiosk",
        PaymentMethod::Bnpl { .. } => "valu",
        PaymentMethod::BankInstallments => "installments",
        PaymentMethod::ApplePay => "apple_pay",
        PaymentMethod::InstaPay => "instapay",
        PaymentMethod::PayPal => "paypal",
        PaymentMethod::GooglePay => "google_pay",
        PaymentMethod::Link => "link",
        PaymentMethod::Other { .. } => unreachable!("handled above"),
    };
    config
        .get("method_ids")
        .unwrap_or(DEFAULT_METHOD_IDS)
        .split(',')
        .filter_map(|entry| entry.split_once('='))
        .find(|(name, _)| name.trim().eq_ignore_ascii_case(key))
        .map(|(_, id)| {
            let id = id.trim();
            id.parse::<i64>().map_or_else(|_| Value::String(id.to_owned()), Value::from)
        })
        .ok_or_else(|| {
            Error::InvalidRequest(format!(
                "no Fawaterak payment_method_id is configured for {method} (set `{key}=<id>` in method_ids)"
            ))
        })
}

fn error_fields(body: &Value) -> (Option<String>, Option<String>) {
    let message = first_text(body, &["/message", "/data/message"])
        .or_else(|| body.get("message").map(Value::to_string));
    (first_text(body, &["/status"]), message)
}

fn ensure_ok(http: &Http<'_>, response: HttpResponse) -> Result<HttpResponse> {
    let response = http.ensure(response, error_fields)?;
    if text(&response.body, "/status").is_some_and(|status| status != "success") {
        return Err(http.provider_error(&response, error_fields));
    }
    Ok(response)
}

fn bearer(config: &DriverConfig) -> Result<Vec<(&'static str, String)>> {
    Ok(vec![(
        "Authorization",
        format!("Bearer {}", config.secret("api_key")?.expose()),
    )])
}

fn method_of(name: &str) -> PaymentMethod {
    let lower = name.to_ascii_lowercase();
    if lower.contains("fawry") {
        PaymentMethod::FawryReference
    } else if lower.contains("meeza") {
        PaymentMethod::Meeza
    } else if lower.contains("aman") {
        PaymentMethod::AMAN
    } else if lower.contains("masary") {
        PaymentMethod::MASARY
    } else if lower.contains("wallet") || lower.contains("vodafone") {
        PaymentMethod::Wallet {
            provider: WalletProvider::Any,
        }
    } else if lower.contains("card") || lower.contains("visa") || lower.contains("master") {
        PaymentMethod::Card
    } else if lower.contains("valu") {
        PaymentMethod::VALU
    } else {
        PaymentMethod::other(lower)
    }
}

/// Fawaterak.
#[derive(Debug, Clone, Copy, Default)]
pub struct Fawaterak;

#[async_trait]
impl Gateway for Fawaterak {
    fn name(&self) -> &'static str {
        "fawaterak"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(&["api_key"], &["base_url", "method_ids"], &["api_key"])
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities {
            operations: vec![Operation::Checkout, Operation::Inquire, Operation::Webhook],
            methods: vec![
                "card",
                "wallet",
                "fawry_reference",
                "meeza",
                "kiosk",
                "bnpl",
            ],
            signature_covers_outcome: false,
            signed_timestamp: false,
            partial_refunds: false,
            currencies: crate::gateway::CurrencyFacts::default(),
        }
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let headers = bearer(config)?;
        let method = request
            .primary_method()
            .cloned()
            .unwrap_or(PaymentMethod::Card);
        let method_id = method_id(config, &method)?;
        let customer = &request.customer;
        let cart_total: Value = serde_json::from_str(&request.amount.to_decimal_string())
            .map_err(|error| Error::InvalidRequest(error.to_string()))?;
        let mut redirection = json!({});
        if let Some(url) = &request.return_url {
            for key in ["successUrl", "failUrl", "pendingUrl"] {
                redirection[key] = Value::String(url.clone());
            }
        }
        if let Some(url) = &request.webhook_url {
            redirection["webhookUrl"] = Value::String(url.clone());
        }
        let mut body = json!({
            "payment_method_id": method_id,
            "cartTotal": cart_total,
            "currency": request.amount.currency.code(),
            "customer": {
                "first_name": customer.first_name_or_na(),
                "last_name": customer.last_name_or_na(),
                "email": customer.email,
                "phone": customer.phone,
                "address": customer.street.clone().unwrap_or_else(|| "NA".into()),
            },
            "redirectionUrls": redirection,
            "cartItems": request.items_or_total().iter().map(|item| json!({
                "name": item.name,
                "price": item.unit_price.to_decimal_string(),
                "quantity": item.quantity.to_string(),
            })).collect::<Vec<_>>(),
            "payLoad": {"reference": request.reference},
        });
        if matches!(method, PaymentMethod::Wallet { .. }) {
            let phone = request
                .option_str("wallet_phone")
                .map_or_else(|| customer.phone.clone(), str::to_owned);
            body["mobileWalletNumber"] = Value::String(phone);
        }
        let http = Http::new(config);
        let response = http
            .post_json(
                &format!("{}/api/v2/invoiceInitPay", base(config)),
                &headers,
                &body,
            )
            .await?;
        let response = ensure_ok(&http, response)?;
        let data = response.body.get("data").cloned().unwrap_or(Value::Null);
        let invoice = text(&data, "/invoice_id")
            .ok_or_else(|| Error::decode(&config.name, "the response has no invoice_id"))?;
        let payment = data.get("payment_data").cloned().unwrap_or(Value::Null);
        let reference_code = |pointer: &str, network: &str, qr: Option<&str>| {
            text(&payment, pointer).map(|code| CheckoutAction::ReferenceCode {
                code,
                network: network.to_owned(),
                expires_at: text(&payment, "/expireDate"),
                qr_code: qr.and_then(|pointer| text(&payment, pointer)),
            })
        };
        let action = text(&payment, "/redirectTo")
            .map(|url| CheckoutAction::Redirect { url })
            .or_else(|| reference_code("/fawryCode", "fawry", None))
            .or_else(|| reference_code("/meezaReference", "meeza", Some("/meezaQrCode")))
            .or_else(|| reference_code("/amanCode", "aman", None))
            .or_else(|| reference_code("/masaryCode", "masary", None))
            .ok_or_else(|| {
                Error::decode(
                    &config.name,
                    "payment_data has no redirect URL or payment code",
                )
            })?;
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: Some(invoice),
            status: PaymentStatus::Pending,
            action,
            amount: request.amount.clone(),
            raw_request: http.redact(&body),
            raw_response: http.redact(&response.body),
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let invoice = payment.require_provider_reference(&config.name)?;
        let http = Http::new(config);
        let response = http
            .get(
                &format!("{}/api/v2/getInvoiceData/{invoice}", base(config)),
                &bearer(config)?,
                &[],
            )
            .await?;
        let response = ensure_ok(&http, response)?;
        let data = response.body.get("data").cloned().unwrap_or(Value::Null);
        let paid = match data.get("paid") {
            Some(Value::Number(n)) => n.as_i64() == Some(1),
            Some(Value::Bool(b)) => *b,
            Some(Value::String(s)) => s == "1" || s.eq_ignore_ascii_case("true"),
            _ => false,
        };
        let raw_status = text(&data, "/status_text")
            .unwrap_or_else(|| if paid { "paid".into() } else { "unpaid".into() });
        let status = if paid {
            PaymentStatus::Paid
        } else {
            match raw_status.to_ascii_lowercase().as_str() {
                "expired" => PaymentStatus::Expired,
                "canceled" | "cancelled" => PaymentStatus::Cancelled,
                "failed" => PaymentStatus::Failed,
                "refunded" => PaymentStatus::Refunded,
                _ => PaymentStatus::Pending,
            }
        };
        let mut inquiry = Inquiry::new(status, raw_status);
        inquiry.reference = Some(payment.reference.clone());
        inquiry.provider_reference = Some(invoice.to_owned());
        inquiry.transaction_id =
            first_text(&data, &["/referenceNumber", "/invoice_transaction_id"]);
        let currency = text(&data, "/currency")
            .and_then(|code| Currency::new(&code).ok())
            .unwrap_or_else(|| payment.amount.currency.clone());
        inquiry.amount = data
            .get("total")
            .and_then(|total| Money::from_json_major(total, currency).ok());
        inquiry.method = text(&data, "/payment_method").map(|m| method_of(&m));
        inquiry.raw = http.redact(&response.body);
        Ok(inquiry)
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        let key = config.secret("api_key")?;
        // Fawaterak posts JSON only to URLs containing `_json`; otherwise the same fields arrive
        // as a form.
        let payload = match request.json(&config.name) {
            Ok(payload @ Value::Object(_)) => payload,
            _ => {
                let form = request.form();
                if form.is_empty() {
                    return Err(Error::missing_signature(&config.name));
                }
                Value::Object(
                    form.into_iter()
                        .map(|(key, value)| (key, Value::String(value)))
                        .collect(),
                )
            }
        };
        let received =
            text(&payload, "/hashKey").ok_or_else(|| Error::missing_signature(&config.name))?;
        if let Some(invoice) = text(&payload, "/invoice_id") {
            let invoice_key = text(&payload, "/invoice_key").unwrap_or_default();
            let method = text(&payload, "/payment_method").unwrap_or_default();
            let expected = hmac_sha256_hex(
                key.expose().as_bytes(),
                paid_hash_string(&invoice, &invoice_key, &method).as_bytes(),
            );
            if !hex_eq(&expected, &received) {
                return Err(Error::invalid_signature(&config.name));
            }
            let raw_status = text(&payload, "/invoice_status").unwrap_or_default();
            let status = match raw_status.to_ascii_lowercase().as_str() {
                "paid" => PaymentStatus::Paid,
                "expired" => PaymentStatus::Expired,
                "canceled" | "cancelled" | "unpaid" => PaymentStatus::Cancelled,
                "failed" => PaymentStatus::Failed,
                _ => PaymentStatus::Pending,
            };
            // Only signed fields locate the payment: the invoice id. The status is a hint the
            // pipeline confirms with getInvoiceData.
            let mut event = WebhookEvent::new(
                &config.name,
                status,
                raw_status.clone(),
                format!("{invoice}:{raw_status}"),
            );
            event.provider_reference = Some(invoice);
            event.transaction_id = text(&payload, "/referenceNumber");
            event.method = Some(method_of(&method));
            event.raw = crate::secret::redacted(&payload, &config.secret_values());
            return Ok(event);
        }
        if let Some(reference_id) = text(&payload, "/referenceId") {
            let method =
                first_text(&payload, &["/paymentMethod", "/payment_method"]).unwrap_or_default();
            let expected = hmac_sha256_hex(
                key.expose().as_bytes(),
                expiry_hash_string(&reference_id, &method).as_bytes(),
            );
            if !hex_eq(&expected, &received) {
                return Err(Error::invalid_signature(&config.name));
            }
            let raw_status = text(&payload, "/status").unwrap_or_else(|| "EXPIRED".into());
            let status = if raw_status.eq_ignore_ascii_case("EXPIRED") {
                PaymentStatus::Expired
            } else {
                PaymentStatus::Cancelled
            };
            let mut event = WebhookEvent::new(
                &config.name,
                status,
                raw_status.clone(),
                format!("{reference_id}:{raw_status}"),
            );
            event.transaction_id = Some(reference_id);
            event.method = Some(method_of(&method));
            event.raw = crate::secret::redacted(&payload, &config.secret_values());
            return Ok(event);
        }
        // A failed notification with a `hashKey` is verified above like a paid one (the docs give
        // it the same formula); refund notifications carry no signature at all: reject them.
        Err(Error::missing_signature(&config.name))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The hash Fawaterak's own WooCommerce plugin (`verify_fawaterak_hash_key`, v4.2.7)
    /// computes for vendor key `vendor` and these made-up invoice fields.
    #[test]
    fn official_plugin_vector() {
        assert_eq!(
            hmac_sha256_hex(
                b"vendor",
                paid_hash_string("1000460", "eESoaX8Gr2B5xmH", "Card").as_bytes()
            ),
            "bb02cb97866dfb34aac57d0ca849afcaaf811652eb4fddc841eedee2129965c3"
        );
    }

    #[test]
    fn form_posted_webhooks_verify_too() {
        let config = DriverConfig::new("fawaterak").credential("api_key", "vendor");
        let hash = hmac_sha256_hex(
            b"vendor",
            paid_hash_string("1001", "abc", "Card").as_bytes(),
        );
        let body = format!(
            "hashKey={hash}&invoice_id=1001&invoice_key=abc&payment_method=Card&invoice_status=paid"
        );
        let request = IncomingRequest::post(body.clone().into_bytes())
            .header("content-type", "application/x-www-form-urlencoded");
        let event = Fawaterak.parse_webhook(&config, &request).unwrap();
        assert_eq!(event.provider_reference.as_deref(), Some("1001"));
        let forged = IncomingRequest::post(body.replace("1001", "1002").into_bytes())
            .header("content-type", "application/x-www-form-urlencoded");
        assert!(Fawaterak.parse_webhook(&config, &forged).is_err());
    }

    #[test]
    fn hash_strings_follow_the_documentation() {
        assert_eq!(
            paid_hash_string("1001", "abc", "Card"),
            "InvoiceId=1001&InvoiceKey=abc&PaymentMethod=Card"
        );
        assert_eq!(
            expiry_hash_string("r1", "Fawry"),
            "referenceId=r1&PaymentMethod=Fawry"
        );
    }

    #[test]
    fn webhooks_verify_locate_by_signed_fields_and_fail_closed() {
        let config = DriverConfig::new("fawaterak").credential("api_key", "vendor");
        let hash = hmac_sha256_hex(
            b"vendor",
            paid_hash_string("1001", "abc", "Card").as_bytes(),
        );
        let body = json!({
            "hashKey": hash, "invoice_id": 1001, "invoice_key": "abc", "payment_method": "Card",
            "invoice_status": "paid", "pay_load": {"reference": "pay_attacker_chosen"}, "referenceNumber": "R1"
        });
        let event = Fawaterak
            .parse_webhook(
                &config,
                &IncomingRequest::post(body.to_string().into_bytes()),
            )
            .unwrap();
        assert_eq!(event.status, PaymentStatus::Paid);
        assert_eq!(event.provider_reference.as_deref(), Some("1001"));
        assert_eq!(
            event.reference, None,
            "unsigned pay_load never locates a payment"
        );
        assert!(!Fawaterak.capabilities().signature_covers_outcome);

        let mut forged = body.clone();
        forged["invoice_id"] = json!(1002);
        assert!(matches!(
            Fawaterak.parse_webhook(
                &config,
                &IncomingRequest::post(forged.to_string().into_bytes())
            ),
            Err(Error::InvalidSignature { .. })
        ));
        let unsigned = json!({"invoice_id": 1001, "invoice_status": "paid"});
        assert!(matches!(
            Fawaterak.parse_webhook(
                &config,
                &IncomingRequest::post(unsigned.to_string().into_bytes())
            ),
            Err(Error::MissingSignature { .. })
        ));
        let expired_hash = hmac_sha256_hex(b"vendor", expiry_hash_string("r9", "Fawry").as_bytes());
        let expired = json!({"hashKey": expired_hash, "referenceId": "r9", "paymentMethod": "Fawry", "status": "EXPIRED"});
        let event = Fawaterak
            .parse_webhook(
                &config,
                &IncomingRequest::post(expired.to_string().into_bytes()),
            )
            .unwrap();
        assert_eq!(event.status, PaymentStatus::Expired);
        let refund = json!({"hashKey": "x", "transactionId": "t", "status": "REFUNDED"});
        assert!(
            Fawaterak
                .parse_webhook(
                    &config,
                    &IncomingRequest::post(refund.to_string().into_bytes())
                )
                .is_err()
        );
    }

    #[test]
    fn method_ids_are_configurable() {
        let config = DriverConfig::new("fawaterak");
        assert_eq!(method_id(&config, &PaymentMethod::Card).unwrap(), json!(2));
        assert_eq!(
            method_id(&config, &PaymentMethod::FawryReference).unwrap(),
            json!(3)
        );
        assert!(method_id(&config, &PaymentMethod::AMAN).is_err());
        let config = config.option("method_ids", "card=7,aman=12");
        assert_eq!(method_id(&config, &PaymentMethod::AMAN).unwrap(), json!(12));
        assert_eq!(
            method_id(&config, &PaymentMethod::other("99")).unwrap(),
            json!(99)
        );
    }
}
