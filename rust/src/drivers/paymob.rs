//! Paymob (Accept): the Intention API / unified checkout (`paymob`) and the legacy Accept API
//! (`paymob_legacy`: auth token → order → payment key → iframe, wallet redirect, kiosk code).
//!
//! Credentials: `secret_key` (Intention API, refunds, voids), `api_key` (auth tokens for
//! inquiries and the legacy flow), `hmac_secret` (callbacks). Options: `public_key`,
//! `integration_ids`, `iframe_id` (legacy cards), `base_url` (regional hosts), `checkout_url`.
//!
//! `integration_ids` is a comma-separated list of integration ids, each optionally prefixed with
//! the method it serves: `card=4097558,wallet=4097560,kiosk=4097561,valu=4097562,installments=…,
//! apple_pay=…,souhoola=…`. Bare ids are offered when no method is requested.

use async_trait::async_trait;
use serde_json::{Map, Value, json};

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest, Item};
use crate::config::DriverConfig;
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, ConfigKeys, Gateway, IncomingRequest, Inquiry, OperationResult, OperationStatus,
    PaymentRef, RefundRequest, ReturnOutcome, WebhookEvent, WebhookKind, value_text,
};
use crate::http::{Http, HttpResponse, first_text, text};
use crate::method::{BnplProvider, PaymentMethod, WalletProvider};
use crate::money::{Currency, Money};
use crate::signature::{hex_eq, hmac_sha512_hex};
use crate::status::PaymentStatus;

const DEFAULT_BASE: &str = "https://accept.paymob.com";

/// The fields of a transaction callback, in the order Paymob concatenates them for the HMAC.
/// `id` and `order` differ between the POST body (`obj.id`, `obj.order.id`) and the GET return.
pub const HMAC_FIELDS: [&str; 20] = [
    "amount_cents",
    "created_at",
    "currency",
    "error_occured",
    "has_parent_transaction",
    "id",
    "integration_id",
    "is_3d_secure",
    "is_auth",
    "is_capture",
    "is_refunded",
    "is_standalone_payment",
    "is_voided",
    "order.id",
    "owner",
    "pending",
    "source_data.pan",
    "source_data.sub_type",
    "source_data.type",
    "success",
];

fn base(config: &DriverConfig) -> String {
    config.base_url(DEFAULT_BASE, DEFAULT_BASE)
}

/// The boolean fields of [`HMAC_FIELDS`]. Paymob's official plugins render them as `true` when the
/// value is JSON `true` and `false` otherwise, so a `null` or missing flag signs as `false`.
pub const HMAC_BOOLEAN_FIELDS: [&str; 10] = [
    "error_occured",
    "has_parent_transaction",
    "is_3d_secure",
    "is_auth",
    "is_capture",
    "is_refunded",
    "is_standalone_payment",
    "is_voided",
    "pending",
    "success",
];

/// The string Paymob signs for a transaction object (the POST callback's `obj`): booleans as
/// `true`/`false` (a `null` flag as `false`), other `null` or missing values as empty.
#[must_use]
pub fn transaction_hmac_string(obj: &Value) -> String {
    HMAC_FIELDS
        .iter()
        .map(|field| {
            let pointer = format!("/{}", field.replace('.', "/"));
            let value = obj.pointer(&pointer);
            if HMAC_BOOLEAN_FIELDS.contains(field) {
                let flag = matches!(value, Some(Value::Bool(true)));
                return flag.to_string();
            }
            value.map(value_text).unwrap_or_default()
        })
        .collect()
}

/// The string Paymob signs for the GET return (flat query keys; the order id arrives as `order`
/// or `order_id`).
#[must_use]
pub fn return_hmac_string(query: &std::collections::BTreeMap<String, String>) -> String {
    HMAC_FIELDS
        .iter()
        .map(|field| {
            let value = match *field {
                "order.id" => query.get("order").or_else(|| query.get("order_id")),
                other => query.get(other),
            };
            value.cloned().unwrap_or_default()
        })
        .collect()
}

fn hmac_of(config: &DriverConfig, message: &str) -> Result<String> {
    let secret = config.secret("hmac_secret")?;
    Ok(hmac_sha512_hex(
        secret.expose().as_bytes(),
        message.as_bytes(),
    ))
}

/// A boolean flag, read with the signer's rule ([`transaction_hmac_string`]): only JSON `true` is
/// true. A string `"true"` signs as `false`, so it must read as `false` too, or a signature over a
/// declined transaction would verify a body that claims success.
fn flag(value: &Value, pointer: &str) -> bool {
    matches!(value.pointer(pointer), Some(Value::Bool(true)))
}

fn int(value: &Value, pointer: &str) -> Option<i64> {
    match value.pointer(pointer)? {
        Value::Number(number) => number.as_i64(),
        Value::String(text) => text.parse().ok(),
        _ => None,
    }
}

/// The normalised status of a Paymob transaction object.
#[must_use]
pub fn transaction_status(obj: &Value) -> (PaymentStatus, String) {
    let amount = int(obj, "/amount_cents").unwrap_or(0);
    let refunded = int(obj, "/refunded_amount_cents").unwrap_or(0);
    if flag(obj, "/is_voided") {
        return (PaymentStatus::Voided, "voided".into());
    }
    if flag(obj, "/is_refunded") {
        return if refunded > 0 && refunded < amount {
            (
                PaymentStatus::PartiallyRefunded,
                "partially_refunded".into(),
            )
        } else {
            (PaymentStatus::Refunded, "refunded".into())
        };
    }
    if flag(obj, "/success") {
        if flag(obj, "/is_auth") && !flag(obj, "/is_capture") {
            return (PaymentStatus::Authorized, "authorized".into());
        }
        return (PaymentStatus::Paid, "success".into());
    }
    if flag(obj, "/pending") {
        return (PaymentStatus::Pending, "pending".into());
    }
    (PaymentStatus::Failed, "failed".into())
}

fn method_of(obj: &Value) -> Option<PaymentMethod> {
    let kind = text(obj, "/source_data/type")?.to_ascii_lowercase();
    let sub = text(obj, "/source_data/sub_type")
        .unwrap_or_default()
        .to_ascii_lowercase();
    Some(match kind.as_str() {
        "card" => PaymentMethod::Card,
        "wallet" => PaymentMethod::Wallet {
            provider: if sub.contains("vodafone") {
                WalletProvider::VodafoneCash
            } else {
                WalletProvider::Any
            },
        },
        "aggregator" | "cash_collection" | "kiosk" => PaymentMethod::Kiosk {
            network: crate::method::KioskNetwork::Any,
        },
        "valu" => PaymentMethod::VALU,
        "apple_pay" | "applepay" => PaymentMethod::ApplePay,
        other => PaymentMethod::other(other),
    })
}

fn money_of(obj: &Value) -> Option<Money> {
    let minor = int(obj, "/amount_cents")?;
    let currency = text(obj, "/currency")
        .and_then(|code| Currency::new(&code).ok())
        .unwrap_or(Currency::EGP);
    Some(Money::new(minor, currency))
}

fn error_fields(body: &Value) -> (Option<String>, Option<String>) {
    let message = first_text(body, &["/message", "/detail", "/data/message"]).or_else(|| {
        body.as_object()
            .map(|map| Value::Object(map.clone()).to_string())
            .filter(|text| text.len() > 2)
    });
    (first_text(body, &["/code", "/error_code"]), message)
}

/// The integration ids to offer for a request.
///
/// # Errors
///
/// [`Error::NotConfigured`] without integration ids, [`Error::InvalidRequest`] when a requested
/// method has no integration.
pub fn integration_ids(config: &DriverConfig, methods: &[PaymentMethod]) -> Result<Vec<Value>> {
    let raw = config.require("integration_ids")?;
    let mut bare = Vec::new();
    let mut by_kind: Vec<(String, String)> = Vec::new();
    for entry in raw.split(',').map(str::trim).filter(|e| !e.is_empty()) {
        match entry.split_once('=') {
            Some((kind, id)) => {
                by_kind.push((kind.trim().to_ascii_lowercase(), id.trim().to_owned()))
            }
            None => bare.push(entry.to_owned()),
        }
    }
    let ids: Vec<String> = if methods.is_empty() {
        if bare.is_empty() {
            by_kind.iter().map(|(_, id)| id.clone()).collect()
        } else {
            bare
        }
    } else {
        let mut ids = Vec::new();
        for method in methods {
            if let PaymentMethod::Other { value } = method {
                ids.push(value.clone());
                continue;
            }
            let keys: Vec<String> = match method {
                PaymentMethod::Card => vec!["card".into()],
                PaymentMethod::Meeza => vec!["meeza".into(), "card".into()],
                PaymentMethod::Wallet { .. } => vec!["wallet".into()],
                PaymentMethod::Kiosk { .. } | PaymentMethod::FawryReference => {
                    vec!["kiosk".into()]
                }
                PaymentMethod::BankInstallments => vec!["installments".into()],
                PaymentMethod::ApplePay => vec!["apple_pay".into()],
                PaymentMethod::InstaPay => vec!["instapay".into()],
                PaymentMethod::Bnpl { provider } => vec![match provider {
                    BnplProvider::Valu => "valu".into(),
                    other => serde_json::to_value(other)
                        .ok()
                        .and_then(|v| v.as_str().map(str::to_owned))
                        .unwrap_or_default(),
                }],
                _ => Vec::new(),
            };
            let found: Vec<String> = by_kind
                .iter()
                .filter(|(kind, _)| keys.contains(kind))
                .map(|(_, id)| id.clone())
                .take(1)
                .collect();
            if found.is_empty() {
                return Err(Error::InvalidRequest(format!(
                    "no Paymob integration id is configured for {method} (set `{}=<id>` in integration_ids)",
                    keys.first().cloned().unwrap_or_default()
                )));
            }
            ids.extend(found);
        }
        ids
    };
    if ids.is_empty() {
        return Err(Error::NotConfigured {
            driver: config.name.clone(),
            missing: "integration_ids".into(),
        });
    }
    Ok(ids
        .into_iter()
        .map(|id| id.parse::<i64>().map_or(Value::String(id), Value::from))
        .collect())
}

fn billing_data(request: &CheckoutRequest) -> Value {
    let customer = &request.customer;
    let na = |value: &Option<String>| {
        value
            .clone()
            .filter(|v| !v.is_empty())
            .unwrap_or_else(|| "NA".into())
    };
    json!({
        "first_name": customer.first_name_or_na(),
        "last_name": customer.last_name_or_na(),
        "email": if customer.email.is_empty() { "NA" } else { customer.email.as_str() },
        "phone_number": if customer.phone.is_empty() { "NA" } else { customer.phone.as_str() },
        "street": na(&customer.street),
        "building": "NA",
        "floor": "NA",
        "apartment": "NA",
        "city": na(&customer.city),
        "country": customer.country.clone().unwrap_or_else(|| "EG".into()),
        "state": "NA",
    })
}

fn paymob_items(items: &[Item], legacy: bool) -> Vec<Value> {
    items
        .iter()
        .map(|item| {
            let name: String = item.name.chars().take(50).collect();
            let mut value = json!({
                "name": name,
                "description": item.description.clone().unwrap_or_else(|| item.name.chars().take(255).collect()),
                "quantity": item.quantity,
            });
            value[if legacy { "amount_cents" } else { "amount" }] = Value::from(item.unit_price.minor);
            value
        })
        .collect()
}

fn token_header(config: &DriverConfig) -> Result<Vec<(&'static str, String)>> {
    Ok(vec![(
        "Authorization",
        format!("Token {}", config.secret("secret_key")?.expose()),
    )])
}

async fn auth_token(http: &Http<'_>, config: &DriverConfig) -> Result<String> {
    let api_key = config.secret("api_key")?;
    let response = http
        .post_json_read_only(
            &format!("{}/api/auth/tokens", base(config)),
            &[],
            &json!({"api_key": api_key.expose()}),
        )
        .await?;
    let response = http.ensure(response, error_fields)?;
    text(&response.body, "/token")
        .ok_or_else(|| Error::decode(&config.name, "the auth response has no token"))
}

async fn inquire_order(config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
    let http = Http::new(config);
    let token = auth_token(&http, config).await?;
    let mut body = json!({"auth_token": token, "merchant_order_id": payment.reference});
    if let Some(order) = &payment.provider_reference
        && order.chars().all(|c| c.is_ascii_digit())
    {
        body["order_id"] = Value::String(order.clone());
    }
    let response = http
        .post_json_read_only(
            &format!("{}/api/ecommerce/orders/transaction_inquiry", base(config)),
            &[("Authorization", format!("Bearer {token}"))],
            &body,
        )
        .await?;
    if response.status == 404 {
        // No transaction yet: the customer hasn't paid.
        let mut inquiry = Inquiry::new(PaymentStatus::Pending, "not_found");
        inquiry.reference = Some(payment.reference.clone());
        inquiry.raw = http.redact(&response.body);
        return Ok(inquiry);
    }
    let response = http.ensure(response, error_fields)?;
    Ok(inquiry_from_transaction(&http, &response.body, payment))
}

fn inquiry_from_transaction(http: &Http<'_>, obj: &Value, payment: &PaymentRef) -> Inquiry {
    let (status, raw_status) = transaction_status(obj);
    let mut inquiry = Inquiry::new(status, raw_status);
    inquiry.reference = first_text(obj, &["/order/merchant_order_id", "/merchant_order_id"])
        .or_else(|| Some(payment.reference.clone()));
    inquiry.provider_reference = first_text(obj, &["/order/id", "/order"]);
    inquiry.transaction_id = text(obj, "/id");
    inquiry.amount = money_of(obj);
    inquiry.refunded = int(obj, "/refunded_amount_cents").map(|minor| {
        Money::new(
            minor,
            inquiry
                .amount
                .as_ref()
                .map_or(Currency::EGP, |m| m.currency.clone()),
        )
    });
    inquiry.method = method_of(obj);
    inquiry.raw = http.redact(obj);
    inquiry
}

fn operation_result(http: &Http<'_>, response: &HttpResponse, amount: Money) -> OperationResult {
    let body = &response.body;
    let status = if flag(body, "/success") {
        OperationStatus::Succeeded
    } else if flag(body, "/pending") {
        OperationStatus::Pending
    } else {
        OperationStatus::Failed
    };
    OperationResult {
        status,
        provider_id: text(body, "/id"),
        amount,
        raw: http.redact(body),
    }
}

fn parse_transaction_callback(
    config: &DriverConfig,
    request: &IncomingRequest,
) -> Result<WebhookEvent> {
    let received = request
        .query_value("hmac")
        .or_else(|| request.header_value("hmac"))
        .ok_or_else(|| Error::missing_signature(&config.name))?
        .to_owned();
    let payload = request.json(&config.name)?;
    let kind = text(&payload, "/type").unwrap_or_else(|| "TRANSACTION".into());
    let obj = payload
        .get("obj")
        .ok_or_else(|| Error::decode(&config.name, "the callback has no `obj`"))?;
    let message = if kind.eq_ignore_ascii_case("TOKEN") {
        [
            "card_subtype",
            "created_at",
            "email",
            "id",
            "masked_pan",
            "merchant_id",
            "order_id",
            "token",
        ]
        .iter()
        .map(|key| obj.get(*key).map(value_text).unwrap_or_default())
        .collect::<String>()
    } else {
        transaction_hmac_string(obj)
    };
    if !hex_eq(&hmac_of(config, &message)?, &received) {
        return Err(Error::invalid_signature(&config.name));
    }
    if !kind.eq_ignore_ascii_case("TRANSACTION") {
        return Err(Error::InvalidRequest(format!(
            "Paymob `{kind}` callbacks are not payment events"
        )));
    }
    let (status, raw_status) = transaction_status(obj);
    let id = text(obj, "/id").unwrap_or_default();
    let mut event = WebhookEvent::new(&config.name, status, raw_status, format!("{id}:{status}"));
    event.kind = match status {
        PaymentStatus::Refunded | PaymentStatus::PartiallyRefunded => WebhookKind::Refund,
        PaymentStatus::Voided => WebhookKind::Void,
        _ => WebhookKind::Payment,
    };
    // `merchant_order_id` is not in the signed string: only the signed `order.id` locates the
    // payment, so a valid signature can't be pointed at another payment.
    event.reference = None;
    event.provider_reference = text(obj, "/order/id");
    event.transaction_id = Some(id);
    event.amount = if event.kind == WebhookKind::Refund {
        int(obj, "/refunded_amount_cents")
            .filter(|minor| *minor > 0)
            .map(|minor| Money::new(minor, money_of(obj).map_or(Currency::EGP, |m| m.currency)))
            .or_else(|| money_of(obj))
    } else {
        money_of(obj)
    };
    event.method = method_of(obj);
    event.raw = crate::secret::redacted(&payload, &config.secret_values());
    Ok(event)
}

fn parse_return(config: &DriverConfig, request: &IncomingRequest) -> Result<ReturnOutcome> {
    let fields = request.fields();
    let received = fields
        .get("hmac")
        .cloned()
        .ok_or_else(|| Error::missing_signature(&config.name))?;
    if !hex_eq(&hmac_of(config, &return_hmac_string(&fields))?, &received) {
        return Err(Error::invalid_signature(&config.name));
    }
    Ok(ReturnOutcome {
        reference: fields
            .get("merchant_order_id")
            .cloned()
            .filter(|r| !r.is_empty()),
        provider_reference: fields
            .get("order")
            .or_else(|| fields.get("order_id"))
            .cloned(),
        verified: true,
    })
}

async fn refund_transaction(
    config: &DriverConfig,
    payment: &PaymentRef,
    request: &RefundRequest,
    auth_in_body: bool,
) -> Result<OperationResult> {
    let http = Http::new(config);
    let transaction = payment.require_transaction_id(&config.name)?;
    let mut body = json!({"transaction_id": transaction, "amount_cents": request.amount.minor});
    let headers = if auth_in_body {
        body["auth_token"] = Value::String(auth_token(&http, config).await?);
        Vec::new()
    } else {
        token_header(config)?
    };
    let response = http
        .post_json(
            &format!("{}/api/acceptance/void_refund/refund", base(config)),
            &headers,
            &body,
        )
        .await?;
    let response = http.ensure(response, error_fields)?;
    Ok(operation_result(&http, &response, request.amount.clone()))
}

async fn void_transaction(
    config: &DriverConfig,
    payment: &PaymentRef,
    auth_in_body: bool,
) -> Result<OperationResult> {
    let http = Http::new(config);
    let transaction = payment.require_transaction_id(&config.name)?;
    let mut body = json!({"transaction_id": transaction});
    let headers = if auth_in_body {
        body["auth_token"] = Value::String(auth_token(&http, config).await?);
        Vec::new()
    } else {
        token_header(config)?
    };
    let response = http
        .post_json(
            &format!("{}/api/acceptance/void_refund/void", base(config)),
            &headers,
            &body,
        )
        .await?;
    let response = http.ensure(response, error_fields)?;
    Ok(operation_result(&http, &response, payment.amount.clone()))
}

fn capabilities(legacy: bool) -> Capabilities {
    Capabilities {
        operations: vec![
            Operation::Checkout,
            Operation::Inquire,
            Operation::Refund,
            Operation::Void,
            Operation::Webhook,
            Operation::Return,
        ],
        methods: if legacy {
            vec!["card", "wallet", "kiosk"]
        } else {
            vec![
                "card",
                "wallet",
                "kiosk",
                "bnpl",
                "bank_installments",
                "apple_pay",
                "meeza",
            ]
        },
        signature_covers_outcome: true,
        signed_timestamp: false,
        partial_refunds: true,
        currencies: crate::gateway::CurrencyFacts::default(),
    }
}

/// Paymob Intention API (unified checkout).
#[derive(Debug, Clone, Copy, Default)]
pub struct Paymob;

#[async_trait]
impl Gateway for Paymob {
    fn name(&self) -> &'static str {
        "paymob"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(
            &["secret_key", "api_key", "hmac_secret"],
            &["public_key", "integration_ids", "base_url", "checkout_url"],
            &["secret_key", "public_key", "hmac_secret", "integration_ids"],
        )
    }

    fn capabilities(&self) -> Capabilities {
        capabilities(false)
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let public_key = config.require("public_key")?.to_owned();
        let headers = token_header(config)?;
        let methods = integration_ids(config, &request.methods)?;
        let mut extras = Map::new();
        extras.insert("reference".into(), Value::String(request.reference.clone()));
        extras.extend(request.metadata.clone());
        let mut body = json!({
            "amount": request.amount.minor,
            "currency": request.amount.currency.code(),
            "payment_methods": methods,
            "items": paymob_items(&request.items_or_total(), false),
            "billing_data": billing_data(request),
            "special_reference": request.reference,
            "extras": extras,
        });
        if let Some(url) = &request.webhook_url {
            body["notification_url"] = Value::String(url.clone());
        }
        if let Some(url) = &request.return_url {
            body["redirection_url"] = Value::String(url.clone());
        }
        if let Some(seconds) = request.expires_in {
            body["expiration"] = Value::from(seconds);
        }
        let http = Http::new(config);
        let response = http
            .post_json(&format!("{}/v1/intention/", base(config)), &headers, &body)
            .await?;
        let response = http.ensure(response, error_fields)?;
        let client_secret = text(&response.body, "/client_secret")
            .ok_or_else(|| Error::decode(&config.name, "the intention has no client_secret"))?;
        let checkout_base = config.get("checkout_url").map_or_else(
            || format!("{}/unifiedcheckout/", base(config)),
            str::to_owned,
        );
        let url = format!(
            "{checkout_base}?publicKey={}&clientSecret={}",
            crate::signature::rfc3986(&public_key),
            crate::signature::rfc3986(&client_secret)
        );
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: first_text(&response.body, &["/intention_order_id", "/id"]),
            status: PaymentStatus::Pending,
            action: CheckoutAction::HostedSession {
                session_id: client_secret,
                url,
                script_url: None,
                public_key: Some(public_key),
            },
            amount: request.amount.clone(),
            raw_request: http.redact(&body),
            raw_response: http.redact(&response.body),
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        inquire_order(config, payment).await
    }

    async fn refund(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        refund_transaction(config, payment, request, false).await
    }

    async fn void(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<OperationResult> {
        void_transaction(config, payment, false).await
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        parse_transaction_callback(config, request)
    }

    fn verify_return(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<ReturnOutcome> {
        parse_return(config, request)
    }
}

/// Paymob legacy Accept API: card iframe, wallet redirect, kiosk bill reference.
#[derive(Debug, Clone, Copy, Default)]
pub struct PaymobLegacy;

#[async_trait]
impl Gateway for PaymobLegacy {
    fn name(&self) -> &'static str {
        "paymob_legacy"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(
            &["api_key", "hmac_secret"],
            &["integration_ids", "iframe_id", "base_url"],
            &["api_key", "hmac_secret", "integration_ids"],
        )
    }

    fn capabilities(&self) -> Capabilities {
        capabilities(true)
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let http = Http::new(config);
        let method = request
            .primary_method()
            .cloned()
            .unwrap_or(PaymentMethod::Card);
        let integration = integration_ids(config, std::slice::from_ref(&method))?
            .into_iter()
            .next()
            .ok_or_else(|| Error::NotConfigured {
                driver: config.name.clone(),
                missing: "integration_ids".into(),
            })?;
        let token = auth_token(&http, config).await?;
        let bearer = [("Authorization", format!("Bearer {token}"))];

        let order_body = json!({
            "auth_token": token,
            "delivery_needed": false,
            "amount_cents": request.amount.minor,
            "currency": request.amount.currency.code(),
            "merchant_order_id": request.reference,
            "items": paymob_items(&request.items_or_total(), true),
        });
        let order = http
            .post_json(
                &format!("{}/api/ecommerce/orders", base(config)),
                &bearer,
                &order_body,
            )
            .await?;
        let order = http.ensure(order, error_fields)?;
        let order_id = text(&order.body, "/id")
            .ok_or_else(|| Error::decode(&config.name, "the order has no id"))?;

        let key_body = json!({
            "auth_token": token,
            "amount_cents": request.amount.minor,
            "expiration": request.expires_in.unwrap_or(3_600),
            "order_id": order_id,
            "billing_data": billing_data(request),
            "currency": request.amount.currency.code(),
            "integration_id": integration,
            "lock_order_when_paid": true,
        });
        let key = http
            .post_json(
                &format!("{}/api/acceptance/payment_keys", base(config)),
                &bearer,
                &key_body,
            )
            .await?;
        let key = http.ensure(key, error_fields)?;
        let payment_token = text(&key.body, "/token")
            .ok_or_else(|| Error::decode(&config.name, "the payment key response has no token"))?;

        let (action, status, last) = match &method {
            PaymentMethod::Wallet { .. } => {
                let phone = request
                    .option_str("wallet_phone")
                    .map(str::to_owned)
                    .unwrap_or_else(|| request.customer.phone.clone());
                if phone.trim().is_empty() {
                    return Err(Error::InvalidRequest(
                        "a wallet payment needs the customer's phone (or the `wallet_phone` option)".into(),
                    ));
                }
                let pay = self
                    .pay(
                        &http,
                        config,
                        json!({"identifier": phone, "subtype": "WALLET"}),
                        &payment_token,
                    )
                    .await?;
                let url = first_text(&pay.body, &["/redirect_url", "/iframe_redirection_url"])
                    .ok_or_else(|| {
                        Error::decode(&config.name, "the wallet response has no redirect_url")
                    })?;
                (
                    CheckoutAction::Redirect { url },
                    PaymentStatus::RequiresAction,
                    pay.body,
                )
            }
            PaymentMethod::Kiosk { .. } | PaymentMethod::FawryReference => {
                let pay = self
                    .pay(
                        &http,
                        config,
                        json!({"identifier": "AGGREGATOR", "subtype": "AGGREGATOR"}),
                        &payment_token,
                    )
                    .await?;
                let code = first_text(&pay.body, &["/data/bill_reference", "/bill_reference"])
                    .ok_or_else(|| {
                        Error::decode(&config.name, "the kiosk response has no bill_reference")
                    })?;
                (
                    CheckoutAction::ReferenceCode {
                        code,
                        network: "kiosk".into(),
                        expires_at: None,
                        qr_code: None,
                    },
                    PaymentStatus::Pending,
                    pay.body,
                )
            }
            _ => {
                let iframe = config.require("iframe_id")?;
                (
                    CheckoutAction::Iframe {
                        url: format!(
                            "{}/api/acceptance/iframes/{iframe}?payment_token={payment_token}",
                            base(config)
                        ),
                    },
                    PaymentStatus::Pending,
                    key.body.clone(),
                )
            }
        };
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: Some(order_id),
            status,
            action,
            amount: request.amount.clone(),
            raw_request: http.redact(&json!({"order": order_body, "payment_key": key_body})),
            raw_response: http.redact(&json!({"order": order.body, "payment": last})),
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        inquire_order(config, payment).await
    }

    async fn refund(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        refund_transaction(config, payment, request, true).await
    }

    async fn void(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<OperationResult> {
        void_transaction(config, payment, true).await
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        parse_transaction_callback(config, request)
    }

    fn verify_return(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<ReturnOutcome> {
        parse_return(config, request)
    }
}

impl PaymobLegacy {
    async fn pay(
        &self,
        http: &Http<'_>,
        config: &DriverConfig,
        source: Value,
        payment_token: &str,
    ) -> Result<HttpResponse> {
        let response = http
            .post_json(
                &format!("{}/api/acceptance/payments/pay", base(config)),
                &[],
                &json!({"source": source, "payment_token": payment_token}),
            )
            .await?;
        http.ensure(response, error_fields)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The transaction from Paymob's HMAC documentation page.
    pub(crate) fn documented_obj() -> Value {
        json!({
            "id": 192_036_465,
            "pending": false,
            "amount_cents": 100_000,
            "success": true,
            "is_auth": false,
            "is_capture": false,
            "is_standalone_payment": true,
            "is_voided": false,
            "is_refunded": false,
            "is_3d_secure": true,
            "integration_id": 4_097_558,
            "has_parent_transaction": false,
            "order": {"id": 217_503_754, "merchant_order_id": "pay_doc"},
            "created_at": "2024-06-13T11:33:44.592345",
            "currency": "EGP",
            "source_data": {"pan": "2346", "type": "card", "sub_type": "MasterCard"},
            "error_occured": false,
            "owner": 302_852
        })
    }

    #[test]
    fn concatenation_matches_the_documented_string() {
        assert_eq!(
            transaction_hmac_string(&documented_obj()),
            "1000002024-06-13T11:33:44.592345EGPfalsefalse1920364654097558truefalsefalsefalsetruefalse217503754302852false2346MasterCardcardtrue"
        );
        let query: std::collections::BTreeMap<String, String> = [
            ("amount_cents", "100000"),
            ("created_at", "2024-06-13T11:33:44.592345"),
            ("currency", "EGP"),
            ("error_occured", "false"),
            ("has_parent_transaction", "false"),
            ("id", "192036465"),
            ("integration_id", "4097558"),
            ("is_3d_secure", "true"),
            ("is_auth", "false"),
            ("is_capture", "false"),
            ("is_refunded", "false"),
            ("is_standalone_payment", "true"),
            ("is_voided", "false"),
            ("order", "217503754"),
            ("owner", "302852"),
            ("pending", "false"),
            ("source_data.pan", "2346"),
            ("source_data.sub_type", "MasterCard"),
            ("source_data.type", "card"),
            ("success", "true"),
        ]
        .into_iter()
        .map(|(k, v)| (k.to_owned(), v.to_owned()))
        .collect();
        assert_eq!(
            return_hmac_string(&query),
            transaction_hmac_string(&documented_obj())
        );
    }

    /// Known-answer vectors produced by Paymob's official WooCommerce plugin
    /// (`PaymobAccept/accept-woocommerce`, `helpers/admin-helper.php`: the TRANSACTION
    /// normalisation in `callback()` and `AdminHelper::hash`) with the secret below.
    const PLUGIN_SECRET: &[u8] = b"egypay-test-hmac-secret";

    #[test]
    fn official_plugin_vector_for_the_documented_transaction() {
        assert_eq!(
            hmac_sha512_hex(
                PLUGIN_SECRET,
                transaction_hmac_string(&documented_obj()).as_bytes()
            ),
            "56014a07c6ebce463376311b93ef2d5cfcf0265c357cac3e0055c83e0746a48a27d483e02ae5e64772a9316c994edc5f17d450413e04765da8518ffc8a674480"
        );
    }

    #[test]
    fn official_plugin_vector_for_null_fields() {
        // A wallet transaction: `is_3d_secure` and `source_data.sub_type` are null. The plugin
        // signs the null flag as `false` and the null text as empty.
        let obj = json!({
            "id": 192_036_466, "pending": false, "amount_cents": 5_000, "success": false,
            "is_auth": false, "is_capture": false, "is_standalone_payment": true,
            "is_voided": false, "is_refunded": false, "is_3d_secure": null,
            "integration_id": 4_097_560, "has_parent_transaction": false,
            "order": {"id": 217_503_755}, "created_at": "2024-06-13T11:40:00.000000",
            "currency": "EGP",
            "source_data": {"pan": "01010101010", "type": "wallet", "sub_type": null},
            "error_occured": false, "owner": 302_852
        });
        assert_eq!(
            transaction_hmac_string(&obj),
            "50002024-06-13T11:40:00.000000EGPfalsefalse1920364664097560falsefalsefalsefalsetruefalse217503755302852false01010101010walletfalse"
        );
        assert_eq!(
            hmac_sha512_hex(PLUGIN_SECRET, transaction_hmac_string(&obj).as_bytes()),
            "791f490ae9099f0aba82d6389265288698c953eeb6b63b7cea519523d190e531be456318e04dce0eff094ed153129dbba7c67841b8117ac841b02524c71a2f74"
        );
    }

    #[test]
    fn statuses_map_from_flags() {
        let mut obj = documented_obj();
        assert_eq!(transaction_status(&obj).0, PaymentStatus::Paid);
        obj["is_auth"] = json!(true);
        assert_eq!(transaction_status(&obj).0, PaymentStatus::Authorized);
        obj["is_auth"] = json!(false);
        obj["is_refunded"] = json!(true);
        obj["refunded_amount_cents"] = json!(40_000);
        assert_eq!(transaction_status(&obj).0, PaymentStatus::PartiallyRefunded);
        obj["refunded_amount_cents"] = json!(100_000);
        assert_eq!(transaction_status(&obj).0, PaymentStatus::Refunded);
        obj["is_voided"] = json!(true);
        assert_eq!(transaction_status(&obj).0, PaymentStatus::Voided);
        let pending = json!({"success": false, "pending": true});
        assert_eq!(transaction_status(&pending).0, PaymentStatus::Pending);
        let failed = json!({"success": false, "pending": false});
        assert_eq!(transaction_status(&failed).0, PaymentStatus::Failed);
    }

    #[test]
    fn integration_ids_map_methods() {
        let config = DriverConfig::new("paymob")
            .option("integration_ids", "card=11, wallet=22,kiosk=33,valu=44,99");
        assert_eq!(integration_ids(&config, &[]).unwrap(), vec![json!(99)]);
        assert_eq!(
            integration_ids(
                &config,
                &[PaymentMethod::VODAFONE_CASH, PaymentMethod::VALU]
            )
            .unwrap(),
            vec![json!(22), json!(44)]
        );
        assert_eq!(
            integration_ids(&config, &[PaymentMethod::other("card")]).unwrap(),
            vec![json!("card")]
        );
        assert!(integration_ids(&config, &[PaymentMethod::ApplePay]).is_err());
        let only_kinds = DriverConfig::new("paymob").option("integration_ids", "card=11,wallet=22");
        assert_eq!(
            integration_ids(&only_kinds, &[]).unwrap(),
            vec![json!(11), json!(22)]
        );
        assert!(integration_ids(&DriverConfig::new("paymob"), &[]).is_err());
    }

    #[test]
    fn webhooks_verify_and_fail_closed() {
        let config = DriverConfig::new("paymob").credential("hmac_secret", "hmac-secret");
        let obj = documented_obj();
        let hmac = hmac_sha512_hex(b"hmac-secret", transaction_hmac_string(&obj).as_bytes());
        let body = json!({"type": "TRANSACTION", "obj": obj}).to_string();
        let request =
            IncomingRequest::post(body.clone().into_bytes()).query_param("hmac", hmac.clone());
        let event = Paymob.parse_webhook(&config, &request).unwrap();
        assert_eq!(event.status, PaymentStatus::Paid);
        // The unsigned merchant reference never locates the payment; the signed order id does.
        assert_eq!(event.reference, None);
        assert!(event.provider_reference.is_some());
        assert_eq!(event.amount, Some(Money::egp(100_000)));
        assert_eq!(event.transaction_id.as_deref(), Some("192036465"));
        assert_eq!(event.method, Some(PaymentMethod::Card));
        assert_eq!(event.event_key, "192036465:paid");

        // The legacy trap: `success: true` with no hmac, or a tampered amount.
        let unsigned = IncomingRequest::post(body.clone().into_bytes());
        assert!(matches!(
            Paymob.parse_webhook(&config, &unsigned),
            Err(Error::MissingSignature { .. })
        ));
        let tampered = body.replace("100000", "1");
        let tampered =
            IncomingRequest::post(tampered.into_bytes()).query_param("hmac", hmac.clone());
        assert!(matches!(
            Paymob.parse_webhook(&config, &tampered),
            Err(Error::InvalidSignature { .. })
        ));
        let no_secret = DriverConfig::new("paymob");
        assert!(matches!(
            Paymob.parse_webhook(&no_secret, &request),
            Err(Error::NotConfigured { .. })
        ));
    }
}
