//! FawryPay: reference codes paid at Fawry outlets (`PayAtFawry`), wallet request-to-pay
//! (`MWALLET`), valU, the hosted checkout for cards and everything else, status v2, refunds,
//! cancelling unpaid references and the V2 server notification.
//!
//! Credentials: `secure_key`. Options: `merchant_code`, `base_url`
//! (`https://atfawry.fawrystaging.com` / `https://www.atfawry.com`, the server APIs),
//! `checkout_base_url` (`https://atfawry.fawrystaging.com` / `https://atfawry.com`, the hosted
//! checkout; defaults to `base_url` when that is set), `charge_path`, `checkout_init_path`.
//!
//! Fawry signs with plain SHA-256 over the concatenated fields followed by the secure key.

use async_trait::async_trait;
use serde_json::{Value, json};

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest, Item, Language};
use crate::config::DriverConfig;
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, ConfigKeys, Gateway, IncomingRequest, Inquiry, OperationResult, OperationStatus,
    PaymentRef, RefundRequest, ReturnOutcome, WebhookEvent, WebhookKind,
};
use crate::http::{Http, first_text, text};
use crate::method::{BnplProvider, PaymentMethod, WalletProvider};
use crate::money::{Currency, Money};
use crate::signature::{hex_eq, sha256_hex};
use crate::status::PaymentStatus;

fn base(config: &DriverConfig) -> String {
    config.base_url(
        "https://atfawry.fawrystaging.com",
        "https://www.atfawry.com",
    )
}

/// The hosted checkout's host. Fawry's docs give production as `https://atfawry.com` (no `www`)
/// for `/fawrypay-api/api/payments/init` and the `/atfawry/plugin/` page.
fn checkout_base(config: &DriverConfig) -> String {
    if let Some(url) = config.get("checkout_base_url") {
        return url.trim_end_matches('/').to_owned();
    }
    config.base_url("https://atfawry.fawrystaging.com", "https://atfawry.com")
}

fn sign(parts: &[&str], secure_key: &str) -> String {
    let mut message = parts.concat();
    message.push_str(secure_key);
    sha256_hex(message.as_bytes())
}

/// Normalise a Fawry order status (any letter case).
#[must_use]
pub fn status_of(raw: &str) -> PaymentStatus {
    match raw.to_ascii_uppercase().as_str() {
        "PAID" | "DELIVERED" => PaymentStatus::Paid,
        "CANCELED" | "CANCELLED" => PaymentStatus::Cancelled,
        "REFUNDED" => PaymentStatus::Refunded,
        "PARTIAL_REFUNDED" | "PARTIALLY_REFUNDED" => PaymentStatus::PartiallyRefunded,
        "EXPIRED" => PaymentStatus::Expired,
        "FAILED" => PaymentStatus::Failed,
        _ => PaymentStatus::Pending,
    }
}

/// A decimal amount as Fawry signs it: exactly two digits after the point.
fn two_dp(value: Option<&Value>) -> String {
    value
        .and_then(|value| Money::from_json_major(value, Currency::EGP).ok())
        .map_or_else(String::new, |money| money.to_decimal_string())
}

/// The string a V2 server notification is signed over (without the secure key).
#[must_use]
pub fn notification_string(payload: &Value) -> String {
    let field = |key: &str| text(payload, &format!("/{key}")).unwrap_or_default();
    [
        field("fawryRefNumber"),
        field("merchantRefNumber"),
        two_dp(payload.get("paymentAmount")),
        two_dp(payload.get("orderAmount")),
        field("orderStatus"),
        field("paymentMethod"),
        field("paymentRefrenceNumber"),
    ]
    .concat()
}

fn method_of(raw: &str) -> PaymentMethod {
    match raw.to_ascii_uppercase().as_str() {
        "PAYATFAWRY" => PaymentMethod::FawryReference,
        "CARD" => PaymentMethod::Card,
        "MWALLET" => PaymentMethod::Wallet {
            provider: WalletProvider::Any,
        },
        "VALU" => PaymentMethod::VALU,
        other => PaymentMethod::other(other.to_ascii_lowercase()),
    }
}

fn error_fields(body: &Value) -> (Option<String>, Option<String>) {
    (
        first_text(body, &["/statusCode", "/code"]),
        first_text(body, &["/statusDescription", "/description", "/message"]),
    )
}

fn language(language: Language) -> &'static str {
    match language {
        Language::Ar => "ar-eg",
        Language::En => "en-gb",
    }
}

fn charge_items(items: &[Item]) -> Vec<Value> {
    items
        .iter()
        .map(|item| {
            json!({
                "itemId": item.id,
                "description": item.description.clone().unwrap_or_else(|| item.name.clone()),
                "price": item.unit_price.to_decimal_string(),
                "quantity": item.quantity,
            })
        })
        .collect()
}

/// The hosted-checkout signature string (without the secure key): merchant code, reference,
/// customer profile id, return URL, then `itemId + quantity + price` for each item sorted by id.
#[must_use]
pub fn checkout_string(
    merchant_code: &str,
    reference: &str,
    profile: &str,
    return_url: &str,
    items: &[Item],
) -> String {
    let mut sorted: Vec<&Item> = items.iter().collect();
    sorted.sort_by(|a, b| a.id.cmp(&b.id));
    let mut message = format!("{merchant_code}{reference}{profile}{return_url}");
    for item in sorted {
        message.push_str(&item.id);
        message.push_str(&item.quantity.to_string());
        message.push_str(&item.unit_price.to_decimal_string());
    }
    message
}

/// Fawry.
#[derive(Debug, Clone, Copy, Default)]
pub struct Fawry;

#[async_trait]
impl Gateway for Fawry {
    fn name(&self) -> &'static str {
        "fawry"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(
            &["secure_key"],
            &[
                "merchant_code",
                "base_url",
                "checkout_base_url",
                "charge_path",
                "checkout_init_path",
            ],
            &["secure_key", "merchant_code"],
        )
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities {
            operations: vec![
                Operation::Checkout,
                Operation::Inquire,
                Operation::Refund,
                Operation::Cancel,
                Operation::Webhook,
            ],
            methods: vec!["fawry_reference", "card", "wallet", "bnpl"],
            signature_covers_outcome: true,
            signed_timestamp: false,
            partial_refunds: true,
            currencies: crate::gateway::CurrencyFacts::default(),
        }
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let key = config.secret("secure_key")?.expose().to_owned();
        let merchant = config.require("merchant_code")?.to_owned();
        let profile = request.customer.id.clone().unwrap_or_default();
        let items = request.items_or_total();
        let http = Http::new(config);
        let expiry = request.expires_in.map(|seconds| {
            crate::now().timestamp().as_millisecond() + i64::try_from(seconds).unwrap_or(0) * 1_000
        });

        let charge_method = match request.primary_method() {
            Some(PaymentMethod::FawryReference) => Some("PAYATFAWRY"),
            Some(PaymentMethod::Wallet { .. }) => Some("MWALLET"),
            Some(PaymentMethod::Bnpl {
                provider: BnplProvider::Valu,
            }) => Some("VALU"),
            _ => None,
        };

        if let Some(method) = charge_method {
            let amount = request.amount.to_decimal_string();
            let extra = match method {
                "MWALLET" => request
                    .option_str("wallet_phone")
                    .map(str::to_owned)
                    .or_else(|| Some(request.customer.phone.clone()).filter(|p| !p.is_empty()))
                    .ok_or_else(|| {
                        Error::InvalidRequest(
                            "a Fawry wallet payment needs the customer's phone".into(),
                        )
                    })?,
                "VALU" => request
                    .option_str("valu_customer_code")
                    .map(str::to_owned)
                    .ok_or_else(|| {
                        Error::InvalidRequest(
                            "a Fawry valU payment needs the `valu_customer_code` option".into(),
                        )
                    })?,
                _ => String::new(),
            };
            let signature = sign(
                &[
                    &merchant,
                    &request.reference,
                    &profile,
                    method,
                    &amount,
                    &extra,
                ],
                &key,
            );
            let mut body = json!({
                "merchantCode": merchant,
                "merchantRefNum": request.reference,
                "customerProfileId": profile,
                "customerName": request.customer.full_name(),
                "customerMobile": request.customer.phone,
                "customerEmail": request.customer.email,
                "paymentMethod": method,
                "amount": amount,
                "currencyCode": request.amount.currency.code(),
                "language": language(request.language),
                "description": request.description.clone().unwrap_or_else(|| request.reference.clone()),
                "chargeItems": charge_items(&items),
                "signature": signature,
            });
            match method {
                "MWALLET" => body["debitMobileWalletNo"] = Value::String(extra),
                "VALU" => body["valuCustomerCode"] = Value::String(extra),
                _ => {}
            }
            if let Some(expiry) = expiry {
                body["paymentExpiry"] = Value::from(expiry);
            }
            if let Some(url) = &request.webhook_url {
                body["orderWebHookUrl"] = Value::String(url.clone());
            }
            let path = config
                .get("charge_path")
                .unwrap_or("/ECommerceWeb/Fawry/payments/charge");
            let response = http
                .post_json(&format!("{}{path}", base(config)), &[], &body)
                .await?;
            let response = http.ensure(response, error_fields)?;
            if text(&response.body, "/statusCode").is_some_and(|code| code != "200") {
                return Err(http.provider_error(&response, error_fields));
            }
            let reference_number = text(&response.body, "/referenceNumber");
            let action = match method {
                "PAYATFAWRY" => CheckoutAction::ReferenceCode {
                    code: reference_number.clone().ok_or_else(|| {
                        Error::decode(&config.name, "the charge has no referenceNumber")
                    })?,
                    network: "fawry".into(),
                    expires_at: first_text(&response.body, &["/expirationTime", "/paymentExpiry"]),
                    qr_code: None,
                },
                "MWALLET" => CheckoutAction::AwaitApproval {
                    channel: "wallet".into(),
                    qr_code: text(&response.body, "/walletQr").map(|qr| {
                        if qr.starts_with("data:") {
                            qr
                        } else {
                            format!("data:image/png;base64,{qr}")
                        }
                    }),
                },
                _ => CheckoutAction::AwaitApproval {
                    channel: "valu".into(),
                    qr_code: None,
                },
            };
            return Ok(Checkout {
                provider: config.name.clone(),
                reference: request.reference.clone(),
                provider_reference: reference_number,
                status: if method == "PAYATFAWRY" {
                    PaymentStatus::Pending
                } else {
                    PaymentStatus::RequiresAction
                },
                action,
                amount: request.amount.clone(),
                raw_request: http.redact(&body),
                raw_response: http.redact(&response.body),
            });
        }

        // Hosted checkout: cards, and every method the merchant enabled.
        let return_url = request.return_url.clone().ok_or_else(|| {
            Error::InvalidRequest("the Fawry hosted checkout needs a return URL".into())
        })?;
        let signature = sha256_hex(
            format!(
                "{}{key}",
                checkout_string(&merchant, &request.reference, &profile, &return_url, &items)
            )
            .as_bytes(),
        );
        let mut body = json!({
            "merchantCode": merchant,
            "merchantRefNum": request.reference,
            "customerMobile": request.customer.phone,
            "customerEmail": request.customer.email,
            "customerName": request.customer.full_name(),
            "customerProfileId": profile,
            "language": language(request.language),
            "chargeItems": charge_items(&items),
            "returnUrl": return_url,
            "authCaptureModePayment": false,
            "signature": signature,
        });
        if matches!(
            request.primary_method(),
            Some(PaymentMethod::Card | PaymentMethod::Meeza)
        ) {
            body["paymentMethod"] = Value::String("CARD".into());
        }
        if let Some(expiry) = expiry {
            body["paymentExpiry"] = Value::from(expiry);
        }
        if let Some(url) = &request.webhook_url {
            body["orderWebHookUrl"] = Value::String(url.clone());
        }
        let path = config
            .get("checkout_init_path")
            .unwrap_or("/fawrypay-api/api/payments/init");
        let response = http
            .post_json(&format!("{}{path}", checkout_base(config)), &[], &body)
            .await?;
        let response = http.ensure(response, error_fields)?;
        let answer = match &response.body {
            Value::String(text) => text.trim().trim_matches('"').to_owned(),
            Value::Number(number) => number.to_string(),
            other => first_text(other, &["/paymentId", "/payment-id", "/url"]).unwrap_or_default(),
        };
        if answer.is_empty() {
            return Err(Error::decode(
                &config.name,
                "the checkout init response has no payment id",
            ));
        }
        let (url, payment_id) = if answer.starts_with("http") {
            let id = url::Url::parse(&answer).ok().and_then(|url| {
                url.query_pairs()
                    .find(|(k, _)| k == "payment-id")
                    .map(|(_, v)| v.into_owned())
            });
            (answer, id)
        } else {
            (
                format!(
                    "{}/atfawry/plugin/?payment-id={answer}&locale={}&mode=SEPARATED",
                    checkout_base(config),
                    request.language.code()
                ),
                Some(answer),
            )
        };
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: payment_id,
            status: PaymentStatus::Pending,
            action: CheckoutAction::Redirect { url },
            amount: request.amount.clone(),
            raw_request: http.redact(&body),
            raw_response: http.redact(&response.body),
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let key = config.secret("secure_key")?.expose().to_owned();
        let merchant = config.require("merchant_code")?.to_owned();
        let signature = sign(&[&merchant, &payment.reference], &key);
        let http = Http::new(config);
        let response = http
            .get(
                &format!("{}/ECommerceWeb/Fawry/payments/status/v2", base(config)),
                &[],
                &[
                    ("merchantCode", merchant),
                    ("merchantRefNumber", payment.reference.clone()),
                    ("signature", signature),
                ],
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let body = &response.body;
        let raw_status = text(body, "/orderStatus").unwrap_or_else(|| "UNKNOWN".into());
        let mut inquiry = Inquiry::new(status_of(&raw_status), raw_status);
        inquiry.reference =
            text(body, "/merchantRefNumber").or_else(|| Some(payment.reference.clone()));
        inquiry.provider_reference = text(body, "/fawryRefNumber");
        inquiry.transaction_id = text(body, "/fawryRefNumber");
        inquiry.amount = body
            .get("orderAmount")
            .and_then(|v| Money::from_json_major(v, payment.amount.currency.clone()).ok());
        inquiry.refunded = body
            .get("refundedAmount")
            .and_then(|v| Money::from_json_major(v, payment.amount.currency.clone()).ok());
        inquiry.method = text(body, "/paymentMethod").map(|m| method_of(&m));
        inquiry.raw = http.redact(body);
        Ok(inquiry)
    }

    async fn refund(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        let key = config.secret("secure_key")?.expose().to_owned();
        let merchant = config.require("merchant_code")?.to_owned();
        let reference_number = payment
            .transaction_id
            .clone()
            .or_else(|| payment.provider_reference.clone())
            .ok_or_else(|| {
                Error::InvalidRequest("a Fawry refund needs the Fawry reference number".into())
            })?;
        let amount = request.amount.to_decimal_string();
        let reason = request.reason.clone().unwrap_or_default();
        let signature = sign(&[&merchant, &reference_number, &amount, &reason], &key);
        let body = json!({
            "merchantCode": merchant,
            "referenceNumber": reference_number,
            "refundAmount": amount,
            "reason": reason,
            "signature": signature,
        });
        let http = Http::new(config);
        let response = http
            .post_json(
                &format!("{}/ECommerceWeb/Fawry/payments/refund", base(config)),
                &[],
                &body,
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let ok = text(&response.body, "/statusCode").is_none_or(|code| code == "200");
        Ok(OperationResult {
            status: if ok {
                OperationStatus::Succeeded
            } else {
                OperationStatus::Failed
            },
            provider_id: Some(reference_number),
            amount: request.amount.clone(),
            raw: http.redact(&response.body),
        })
    }

    async fn cancel(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<OperationResult> {
        let key = config.secret("secure_key")?.expose().to_owned();
        let merchant = config.require("merchant_code")?.to_owned();
        let order = payment
            .transaction_id
            .clone()
            .or_else(|| payment.provider_reference.clone())
            .ok_or_else(|| {
                Error::InvalidRequest("cancelling needs the Fawry reference number".into())
            })?;
        let lang = "ar-eg";
        let signature = sign(&[&merchant, &order, lang], &key);
        let body = json!({"merchantAccount": merchant, "orderRefNo": order, "lang": lang, "signature": signature});
        let http = Http::new(config);
        let response = http
            .post_json(
                &format!(
                    "{}/ECommerceWeb/api/orders/cancel-unpaid-order",
                    base(config)
                ),
                &[],
                &body,
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let ok = text(&response.body, "/statusCode").is_none_or(|code| code == "200");
        Ok(OperationResult {
            status: if ok {
                OperationStatus::Succeeded
            } else {
                OperationStatus::Failed
            },
            provider_id: Some(order),
            amount: payment.amount.clone(),
            raw: http.redact(&response.body),
        })
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        let key = config.secret("secure_key")?;
        let payload = request.json(&config.name)?;
        let received = text(&payload, "/messageSignature")
            .ok_or_else(|| Error::missing_signature(&config.name))?;
        let expected =
            sha256_hex(format!("{}{}", notification_string(&payload), key.expose()).as_bytes());
        if !hex_eq(&expected, &received) {
            return Err(Error::invalid_signature(&config.name));
        }
        let raw_status = text(&payload, "/orderStatus").unwrap_or_default();
        let status = status_of(&raw_status);
        let fawry_ref = text(&payload, "/fawryRefNumber").unwrap_or_default();
        let mut event = WebhookEvent::new(
            &config.name,
            status,
            raw_status.clone(),
            format!("{fawry_ref}:{}", raw_status.to_ascii_uppercase()),
        );
        event.kind = match status {
            PaymentStatus::Refunded | PaymentStatus::PartiallyRefunded => WebhookKind::Refund,
            _ => WebhookKind::Payment,
        };
        event.reference = text(&payload, "/merchantRefNumber");
        event.provider_reference = Some(fawry_ref.clone()).filter(|r| !r.is_empty());
        event.transaction_id = event.provider_reference.clone();
        event.amount = payload
            .get("orderAmount")
            .and_then(|v| Money::from_json_major(v, Currency::EGP).ok());
        event.method = text(&payload, "/paymentMethod").map(|m| method_of(&m));
        event.raw = crate::secret::redacted(&payload, &config.secret_values());
        Ok(event)
    }

    fn verify_return(
        &self,
        _config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<ReturnOutcome> {
        let fields = request.fields();
        Ok(ReturnOutcome {
            reference: fields
                .get("merchantRefNumber")
                .or_else(|| fields.get("merchantRefNum"))
                .cloned(),
            provider_reference: fields.get("referenceNumber").cloned(),
            verified: false,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    pub(crate) fn notification() -> Value {
        json!({
            "requestId": "c72827d084ea4b88949d91dd2db4996e",
            "fawryRefNumber": "970177",
            "merchantRefNumber": "pay_fawry1",
            "customerMobile": "01004545545",
            "customerMail": "fawry@fawry.com",
            "paymentAmount": 152.0,
            "orderAmount": 150,
            "fawryFees": 2.0,
            "orderStatus": "PAID",
            "paymentMethod": "PAYATFAWRY",
            "paymentTime": 1_607_879_720_568_i64,
            "paymentRefrenceNumber": "1234567",
        })
    }

    #[test]
    fn notification_string_uses_two_decimals_and_the_documented_order() {
        assert_eq!(
            notification_string(&notification()),
            "970177pay_fawry1152.00150.00PAIDPAYATFAWRY1234567"
        );
    }

    #[test]
    fn notifications_verify_and_fail_closed() {
        let config = DriverConfig::new("fawry").credential("secure_key", "fawry-key");
        let mut payload = notification();
        payload["messageSignature"] = Value::String(sha256_hex(
            format!("{}fawry-key", notification_string(&payload)).as_bytes(),
        ));
        let event = Fawry
            .parse_webhook(
                &config,
                &IncomingRequest::post(payload.to_string().into_bytes()),
            )
            .unwrap();
        assert_eq!(event.status, PaymentStatus::Paid);
        assert_eq!(event.reference.as_deref(), Some("pay_fawry1"));
        assert_eq!(event.amount, Some(Money::egp(15_000)));
        assert_eq!(event.method, Some(PaymentMethod::FawryReference));

        let mut tampered = payload.clone();
        tampered["orderStatus"] = json!("REFUNDED");
        assert!(matches!(
            Fawry.parse_webhook(
                &config,
                &IncomingRequest::post(tampered.to_string().into_bytes())
            ),
            Err(Error::InvalidSignature { .. })
        ));
        let unsigned = notification();
        assert!(matches!(
            Fawry.parse_webhook(
                &config,
                &IncomingRequest::post(unsigned.to_string().into_bytes())
            ),
            Err(Error::MissingSignature { .. })
        ));
    }

    #[test]
    fn the_hosted_checkout_uses_the_documented_hosts() {
        let sandbox = DriverConfig::new("fawry");
        assert_eq!(checkout_base(&sandbox), "https://atfawry.fawrystaging.com");
        let mut live = DriverConfig::new("fawry");
        live.mode = crate::config::Mode::Live;
        assert_eq!(checkout_base(&live), "https://atfawry.com");
        assert_eq!(base(&live), "https://www.atfawry.com");
        let custom = live.option("checkout_base_url", "https://example.test/");
        assert_eq!(checkout_base(&custom), "https://example.test");
    }

    /// Signatures computed by running the PHP lines of Fawry's own documentation samples
    /// (create-payment-refno-apis, get-payment-status-v2, refund-issue-api,
    /// cancel-payment-api) with the made-up secure key `TEST_SECURE_KEY`.
    #[test]
    fn documentation_sample_code_vectors() {
        let key = "TEST_SECURE_KEY";
        assert_eq!(
            sign(&["MC123", "pay_1", "", "PAYATFAWRY", "100.50"], key),
            "3e8992470214bf6b696652d5a0f6b6fcab78e8b3eaec86c71b8e1759327bdcb3"
        );
        assert_eq!(
            sign(&["MC123", "pay_1"], key),
            "0364fa08ec6d0a0a4dc0f283ace9c238f032a486d9444c8f39366074f9c94e40"
        );
        assert_eq!(
            sign(&["MC123", "963455678", "25.00", "dup"], key),
            "f35f6caea9bcbea8238bcb601600d83c433de59924ff01c8428e2673f5ebc6c8"
        );
        // Cancel: the PHP and Python samples' order (merchantAccount, orderRefNo, lang), which
        // egypay follows; the table and the JS sample put orderRefNo first.
        assert_eq!(
            sign(&["MC123", "963455678", "ar-eg"], key),
            "513ea258974d8a1a7923f59b15b1ba2a8a348cbbb529d62a7205396fc8978581"
        );
    }

    #[test]
    fn checkout_string_sorts_items() {
        let items = vec![
            Item::new("b", "B", Money::egp(1_000), 2),
            Item::new("a", "A", Money::egp(550), 1),
        ];
        assert_eq!(
            checkout_string("M1", "pay_1", "", "https://r", &items),
            "M1pay_1https://ra15.50b210.00"
        );
        assert_eq!(status_of("New"), PaymentStatus::Pending);
        assert_eq!(
            status_of("partial_refunded"),
            PaymentStatus::PartiallyRefunded
        );
    }
}
