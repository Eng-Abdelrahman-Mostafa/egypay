//! The payment tables: rows, decoding, and the queries the payments layer runs.
//!
//! Every lookup is scoped to a tenant key (`""` outside a tenant), and lookups by a provider's ids
//! are scoped to the provider too, so one tenant's (or provider's) callback can never reach
//! another's transaction.

use laravel::db::{self, Builder, Values, col};
use laravel::time::Timestamp;
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use crate::checkout::CheckoutAction;
use crate::error::{Error, Result};
use crate::method::PaymentMethod;
use crate::money::{Currency, Money};
use crate::status::PaymentStatus;

/// The transactions table.
pub const TRANSACTIONS: &str = "payment_transactions";
/// The status history table.
pub const EVENTS: &str = "payment_transaction_events";
/// The refunds table.
pub const REFUNDS: &str = "payment_refunds";
/// The webhook receipts table.
pub const RECEIPTS: &str = "payment_webhook_receipts";

fn connection() -> Option<String> {
    laravel::config()
        .get::<crate::config::EgypayConfig>()
        .and_then(|config| config.connection.clone())
}

/// A query on one of the payment tables, on the configured connection.
pub fn table(name: &str) -> Builder {
    let builder = db::table(name);
    match connection() {
        Some(connection) => builder.connection(connection),
        None => builder,
    }
}

/// Run `callback` in a transaction on the payment tables' connection. Queries built with
/// [`table`] inside it join the transaction.
///
/// # Errors
///
/// The callback's error (after rolling back) or a database error.
pub async fn transaction<T, F>(callback: F) -> Result<T>
where
    F: AsyncFnOnce() -> Result<T>,
{
    let run = async |_tx: &mut db::Transaction<'_>| -> laravel::Result<T> {
        callback().await.map_err(laravel::Error::from)
    };
    let result = match connection() {
        Some(name) => db::connection(&name)?.transaction(run).await,
        None => db::transaction(run).await,
    };
    result.map_err(Error::from)
}

pub(crate) fn now() -> Timestamp {
    crate::now().timestamp()
}

fn to_json_text<T: Serialize>(value: &T) -> Option<String> {
    serde_json::to_string(value).ok()
}

fn from_json_text<T: for<'de> Deserialize<'de>>(text: Option<&str>) -> Option<T> {
    text.and_then(|text| serde_json::from_str(text).ok())
}

/// Where a status change came from.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum Source {
    /// The checkout call.
    Checkout,
    /// A verified webhook whose signature covers the outcome.
    Webhook,
    /// An inquiry (after a webhook, a return, `sync` or reconciliation).
    Inquiry,
    /// A refund made through egypay.
    Refund,
    /// A void made through egypay.
    Void,
    /// A capture made through egypay.
    Capture,
    /// A cancellation made through egypay.
    Cancel,
    /// Your code, through [`Payments::mark`](crate::payments::Payments::mark).
    Manual,
}

impl Source {
    /// The stored name.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Checkout => "checkout",
            Self::Webhook => "webhook",
            Self::Inquiry => "inquiry",
            Self::Refund => "refund",
            Self::Void => "void",
            Self::Capture => "capture",
            Self::Cancel => "cancel",
            Self::Manual => "manual",
        }
    }
}

#[derive(Debug, Clone, db::FromRow)]
pub(crate) struct TransactionRow {
    id: i64,
    tenant_key: String,
    provider: String,
    driver: String,
    reference: String,
    provider_reference: Option<String>,
    transaction_id: Option<String>,
    idempotency_key: Option<String>,
    fingerprint: Option<String>,
    amount_minor: i64,
    refunded_minor: i64,
    currency: String,
    status: String,
    raw_status: Option<String>,
    method: Option<String>,
    description: Option<String>,
    action: Option<String>,
    customer: Option<String>,
    metadata: Option<String>,
    raw_request: Option<String>,
    raw_response: Option<String>,
    last_error: Option<String>,
    authorized_at: Option<Timestamp>,
    paid_at: Option<Timestamp>,
    failed_at: Option<Timestamp>,
    refunded_at: Option<Timestamp>,
    voided_at: Option<Timestamp>,
    expired_at: Option<Timestamp>,
    cancelled_at: Option<Timestamp>,
    created_at: Option<Timestamp>,
    updated_at: Option<Timestamp>,
}

/// A stored payment.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[non_exhaustive]
pub struct PaymentTransaction {
    /// Row id.
    pub id: i64,
    /// The tenant it belongs to (`""` for central).
    pub tenant_key: String,
    /// The driver config name (`paymob`, `paymob_eg2`, …).
    pub provider: String,
    /// The driver behind it.
    pub driver: String,
    /// Your reference: unguessable, unique per tenant, sent to the provider.
    pub reference: String,
    /// The provider's payment/order/session id.
    pub provider_reference: Option<String>,
    /// The provider's transaction id.
    pub transaction_id: Option<String>,
    /// The idempotency key the checkout used.
    pub idempotency_key: Option<String>,
    /// What was asked for.
    pub amount: Money,
    /// What has been refunded.
    pub refunded: Money,
    /// The normalised status.
    pub status: PaymentStatus,
    /// The provider's last status text.
    pub raw_status: Option<String>,
    /// How it was paid (or requested).
    pub method: Option<PaymentMethod>,
    /// The description sent to the provider.
    pub description: Option<String>,
    /// What the frontend does next.
    pub action: Option<CheckoutAction>,
    /// The customer, as sent.
    pub customer: Option<Value>,
    /// Your metadata.
    pub metadata: Map<String, Value>,
    /// The checkout request, redacted.
    pub raw_request: Value,
    /// The provider's checkout response, redacted.
    pub raw_response: Value,
    /// The last error (provider failure, amount mismatch).
    pub last_error: Option<String>,
    /// When it was authorised.
    pub authorized_at: Option<Timestamp>,
    /// When it was paid.
    pub paid_at: Option<Timestamp>,
    /// When it failed.
    pub failed_at: Option<Timestamp>,
    /// When it was (fully or partly) refunded last.
    pub refunded_at: Option<Timestamp>,
    /// When it was voided.
    pub voided_at: Option<Timestamp>,
    /// When it expired.
    pub expired_at: Option<Timestamp>,
    /// When it was cancelled.
    pub cancelled_at: Option<Timestamp>,
    /// Created.
    pub created_at: Option<Timestamp>,
    /// Updated.
    pub updated_at: Option<Timestamp>,
    #[serde(skip)]
    pub(crate) fingerprint: Option<String>,
}

impl PaymentTransaction {
    pub(crate) fn from_row(row: TransactionRow) -> Result<Self> {
        let currency = Currency::new(&row.currency)?;
        Ok(Self {
            id: row.id,
            tenant_key: row.tenant_key,
            provider: row.provider,
            driver: row.driver,
            reference: row.reference,
            provider_reference: row.provider_reference,
            transaction_id: row.transaction_id,
            idempotency_key: row.idempotency_key,
            amount: Money::new(row.amount_minor, currency.clone()),
            refunded: Money::new(row.refunded_minor, currency),
            status: row.status.parse().map_err(|_| {
                Error::Framework(format!("unknown stored payment status `{}`", row.status))
            })?,
            raw_status: row.raw_status,
            method: from_json_text(row.method.as_deref()),
            description: row.description,
            action: from_json_text(row.action.as_deref()),
            customer: from_json_text(row.customer.as_deref()),
            metadata: from_json_text(row.metadata.as_deref()).unwrap_or_default(),
            raw_request: from_json_text(row.raw_request.as_deref()).unwrap_or(Value::Null),
            raw_response: from_json_text(row.raw_response.as_deref()).unwrap_or(Value::Null),
            last_error: row.last_error,
            authorized_at: row.authorized_at,
            paid_at: row.paid_at,
            failed_at: row.failed_at,
            refunded_at: row.refunded_at,
            voided_at: row.voided_at,
            expired_at: row.expired_at,
            cancelled_at: row.cancelled_at,
            created_at: row.created_at,
            updated_at: row.updated_at,
            fingerprint: row.fingerprint,
        })
    }

    /// What can still be refunded.
    #[must_use]
    pub fn refundable(&self) -> Money {
        Money::new(
            (self.amount.minor - self.refunded.minor).max(0),
            self.amount.currency.clone(),
        )
    }

    /// The reference a driver call needs.
    #[must_use]
    pub fn payment_ref(&self) -> crate::gateway::PaymentRef {
        let mut payment =
            crate::gateway::PaymentRef::new(self.reference.clone(), self.amount.clone());
        payment
            .provider_reference
            .clone_from(&self.provider_reference);
        payment.transaction_id.clone_from(&self.transaction_id);
        payment
    }

    /// The JSON the polling endpoint and frontends get: nothing secret, nothing raw.
    #[must_use]
    pub fn to_frontend(&self) -> Value {
        let link = self.action.as_ref().and_then(CheckoutAction::link);
        serde_json::json!({
            "reference": self.reference,
            "provider": self.provider,
            "status": self.status,
            "amount": self.amount.to_decimal_string(),
            "amount_minor": self.amount.minor,
            "refunded_minor": self.refunded.minor,
            "currency": self.amount.currency.code(),
            "link": link,
            "action": self.action,
            "paid_at": self.paid_at.map(|at| at.to_string()),
        })
    }
}

/// A row of the status history.
#[derive(Debug, Clone, PartialEq, Serialize, db::FromRow)]
#[non_exhaustive]
pub struct TransactionEvent {
    /// Row id.
    pub id: i64,
    /// The transaction.
    pub payment_transaction_id: i64,
    /// The status before (`None` for the first row).
    pub from_status: Option<String>,
    /// The status after.
    pub to_status: String,
    /// Where the change came from ([`Source::as_str`]).
    pub source: String,
    /// The provider's status text.
    pub raw_status: Option<String>,
    /// A note (amount mismatch, error).
    pub note: Option<String>,
    /// The redacted payload behind the change.
    pub payload: Option<String>,
    /// When.
    pub created_at: Option<Timestamp>,
}

/// A refund.
#[derive(Debug, Clone, PartialEq, Serialize, db::FromRow)]
#[non_exhaustive]
pub struct PaymentRefund {
    /// Row id.
    pub id: i64,
    /// The transaction refunded.
    pub payment_transaction_id: i64,
    /// The tenant.
    pub tenant_key: String,
    /// Your refund reference.
    pub refund_reference: String,
    /// The idempotency key.
    pub idempotency_key: Option<String>,
    /// The amount, in minor units.
    pub amount_minor: i64,
    /// The currency.
    pub currency: String,
    /// `pending`, `succeeded` or `failed`.
    pub status: String,
    /// The reason sent.
    pub reason: Option<String>,
    /// The provider's id for the refund.
    pub provider_id: Option<String>,
    /// The provider's response, redacted.
    pub raw: Option<String>,
    /// The error, when it failed.
    pub last_error: Option<String>,
    /// Created.
    pub created_at: Option<Timestamp>,
    /// Updated.
    pub updated_at: Option<Timestamp>,
}

impl PaymentRefund {
    /// The amount.
    ///
    /// # Errors
    ///
    /// When the stored currency is invalid.
    pub fn amount(&self) -> Result<Money> {
        Ok(Money::new(
            self.amount_minor,
            Currency::new(&self.currency)?,
        ))
    }
}

/// A stored webhook receipt.
#[derive(Debug, Clone, PartialEq, Serialize, db::FromRow)]
#[non_exhaustive]
pub struct WebhookReceipt {
    /// Row id.
    pub id: i64,
    /// The tenant the webhook URL named.
    pub tenant_key: String,
    /// The driver config name.
    pub provider: String,
    /// The provider's event key.
    pub event_key: String,
    /// `received`, `processed`, `ignored` or `failed`.
    pub status: String,
    /// The reference of the transaction it settled, once known.
    pub reference: Option<String>,
    /// Processing attempts.
    pub attempts: i64,
    /// The verified, normalised, redacted event (JSON).
    pub event: String,
    /// The last processing error.
    pub last_error: Option<String>,
    /// When it was processed.
    pub processed_at: Option<Timestamp>,
    /// Created.
    pub created_at: Option<Timestamp>,
    /// Updated.
    pub updated_at: Option<Timestamp>,
}

impl WebhookReceipt {
    /// The verified event.
    ///
    /// # Errors
    ///
    /// When the stored JSON doesn't decode.
    pub fn event(&self) -> Result<crate::gateway::WebhookEvent> {
        serde_json::from_str(&self.event)
            .map_err(|error| Error::Framework(format!("stored webhook event: {error}")))
    }
}

/// A new transaction row.
pub(crate) struct NewTransaction<'a> {
    pub tenant_key: &'a str,
    pub provider: &'a str,
    pub driver: &'a str,
    pub reference: &'a str,
    pub idempotency_key: Option<&'a str>,
    pub fingerprint: &'a str,
    pub amount: &'a Money,
    pub method: Option<&'a PaymentMethod>,
    pub description: Option<&'a str>,
    pub customer: &'a Value,
    pub metadata: &'a Map<String, Value>,
}

/// Insert a pending transaction; `None` when the reference or idempotency key is taken.
pub(crate) async fn insert_transaction(new: NewTransaction<'_>) -> Result<Option<i64>> {
    let now = now();
    let values = Values::new()
        .set("tenant_key", new.tenant_key.to_owned())
        .set("provider", new.provider.to_owned())
        .set("driver", new.driver.to_owned())
        .set("reference", new.reference.to_owned())
        .set("idempotency_key", new.idempotency_key.map(str::to_owned))
        .set("fingerprint", new.fingerprint.to_owned())
        .set("amount_minor", new.amount.minor)
        .set("refunded_minor", 0_i64)
        .set("currency", new.amount.currency.code().to_owned())
        .set("status", PaymentStatus::Pending.as_str().to_owned())
        .set("method", new.method.and_then(to_json_text))
        .set("description", new.description.map(str::to_owned))
        .set("customer", to_json_text(new.customer))
        .set("metadata", to_json_text(new.metadata))
        .set("created_at", now)
        .set("updated_at", now);
    let inserted = table(TRANSACTIONS).insert_or_ignore(values).await?;
    if inserted == 0 {
        return Ok(None);
    }
    let id = table(TRANSACTIONS)
        .filter(
            col("tenant_key").eq(new.tenant_key.to_owned())
                & col("reference").eq(new.reference.to_owned()),
        )
        .value::<i64>("id")
        .await?;
    Ok(id)
}

async fn first(builder: Builder) -> Result<Option<PaymentTransaction>> {
    match builder.first::<TransactionRow>().await? {
        Some(row) => PaymentTransaction::from_row(row).map(Some),
        None => Ok(None),
    }
}

/// A transaction by reference within a tenant.
pub(crate) async fn find(tenant_key: &str, reference: &str) -> Result<Option<PaymentTransaction>> {
    first(table(TRANSACTIONS).filter(
        col("tenant_key").eq(tenant_key.to_owned()) & col("reference").eq(reference.to_owned()),
    ))
    .await
}

/// A transaction by row id.
pub(crate) async fn find_id(id: i64) -> Result<Option<PaymentTransaction>> {
    first(table(TRANSACTIONS).filter(col("id").eq(id))).await
}

/// A transaction by row id, locked for update until the surrounding transaction ends.
pub(crate) async fn lock(id: i64) -> Result<PaymentTransaction> {
    first(
        table(TRANSACTIONS)
            .filter(col("id").eq(id))
            .lock_for_update(),
    )
    .await?
    .ok_or_else(|| Error::NotFound(format!("payment transaction #{id}")))
}

/// A transaction by idempotency key within a tenant.
pub(crate) async fn find_by_idempotency_key(
    tenant_key: &str,
    key: &str,
) -> Result<Option<PaymentTransaction>> {
    first(table(TRANSACTIONS).filter(
        col("tenant_key").eq(tenant_key.to_owned()) & col("idempotency_key").eq(key.to_owned()),
    ))
    .await
}

/// A transaction a provider callback names, scoped to the tenant **and** the provider: by your
/// reference, else the provider's payment id, else its transaction id.
pub(crate) async fn find_for_provider(
    tenant_key: &str,
    provider: &str,
    reference: Option<&str>,
    provider_reference: Option<&str>,
    transaction_id: Option<&str>,
) -> Result<Option<PaymentTransaction>> {
    let scope =
        col("tenant_key").eq(tenant_key.to_owned()) & col("provider").eq(provider.to_owned());
    if let Some(reference) = reference.filter(|r| !r.is_empty())
        && let Some(found) = first(
            table(TRANSACTIONS).filter(scope.clone() & col("reference").eq(reference.to_owned())),
        )
        .await?
    {
        return Ok(Some(found));
    }
    if let Some(id) = provider_reference.filter(|r| !r.is_empty())
        && let Some(found) = first(
            table(TRANSACTIONS).filter(scope.clone() & col("provider_reference").eq(id.to_owned())),
        )
        .await?
    {
        return Ok(Some(found));
    }
    if let Some(id) = transaction_id.filter(|r| !r.is_empty()) {
        return first(table(TRANSACTIONS).filter(scope & col("transaction_id").eq(id.to_owned())))
            .await;
    }
    Ok(None)
}

/// Update a transaction row.
pub(crate) async fn update(id: i64, values: Values) -> Result<()> {
    table(TRANSACTIONS)
        .filter(col("id").eq(id))
        .update(values.set("updated_at", now()))
        .await?;
    Ok(())
}

/// Delete a transaction row (a reserved checkout whose provider call failed).
pub(crate) async fn delete(id: i64) -> Result<()> {
    table(EVENTS)
        .filter(col("payment_transaction_id").eq(id))
        .delete()
        .await?;
    table(TRANSACTIONS)
        .filter(col("id").eq(id))
        .delete()
        .await?;
    Ok(())
}

/// Delete a failed checkout attempt reserved under an idempotency key, so the key can retry.
pub(crate) async fn delete_by_idempotency_key(tenant_key: &str, key: &str) -> Result<()> {
    if let Some(payment) = find_by_idempotency_key(tenant_key, key).await? {
        delete(payment.id).await?;
    }
    Ok(())
}

/// Append a history row.
pub(crate) async fn record_event(
    id: i64,
    from: Option<PaymentStatus>,
    to: PaymentStatus,
    source: Source,
    raw_status: Option<&str>,
    note: Option<&str>,
    payload: &Value,
) -> Result<()> {
    table(EVENTS)
        .insert(
            Values::new()
                .set("payment_transaction_id", id)
                .set("from_status", from.map(|status| status.as_str().to_owned()))
                .set("to_status", to.as_str().to_owned())
                .set("source", source.as_str().to_owned())
                .set("raw_status", raw_status.map(str::to_owned))
                .set("note", note.map(str::to_owned))
                .set(
                    "payload",
                    if payload.is_null() {
                        None
                    } else {
                        to_json_text(payload)
                    },
                )
                .set("created_at", now()),
        )
        .await?;
    Ok(())
}

/// The status history of a transaction, oldest first.
pub(crate) async fn events(id: i64) -> Result<Vec<TransactionEvent>> {
    Ok(table(EVENTS)
        .filter(col("payment_transaction_id").eq(id))
        .order_by(col("id").asc())
        .get::<TransactionEvent>()
        .await?)
}

/// Open transactions last touched before `before` and created after `not_before`, least
/// recently checked first (each check touches `updated_at`, so the batch rotates).
pub(crate) async fn stale_open(
    before: Timestamp,
    not_before: Timestamp,
    limit: u64,
    tenant_key: Option<&str>,
) -> Result<Vec<PaymentTransaction>> {
    let open: Vec<String> = [PaymentStatus::Pending, PaymentStatus::RequiresAction]
        .iter()
        .map(|status| status.as_str().to_owned())
        .collect();
    let rows = table(TRANSACTIONS)
        .filter(
            col("status").is_in(open)
                & col("updated_at").lt(before)
                & col("created_at").gt(not_before),
        )
        .when_some(tenant_key.map(str::to_owned), |query, key| {
            query.filter(col("tenant_key").eq(key))
        })
        .order_by(col("updated_at").asc())
        .order_by(col("id").asc())
        .limit(limit)
        .get::<TransactionRow>()
        .await?;
    rows.into_iter().map(PaymentTransaction::from_row).collect()
}

/// Mark a transaction as checked now.
pub(crate) async fn touch(id: i64) -> Result<()> {
    update(id, Values::new()).await
}

/// Insert a refund row; `None` when the reference or idempotency key is taken.
pub(crate) async fn insert_refund(
    payment: &PaymentTransaction,
    refund_reference: &str,
    idempotency_key: Option<&str>,
    amount: &Money,
    reason: Option<&str>,
) -> Result<Option<PaymentRefund>> {
    let now = now();
    let inserted = table(REFUNDS)
        .insert_or_ignore(
            Values::new()
                .set("payment_transaction_id", payment.id)
                .set("tenant_key", payment.tenant_key.clone())
                .set("refund_reference", refund_reference.to_owned())
                .set("idempotency_key", idempotency_key.map(str::to_owned))
                .set("amount_minor", amount.minor)
                .set("currency", amount.currency.code().to_owned())
                .set("status", "pending".to_owned())
                .set("reason", reason.map(str::to_owned))
                .set("created_at", now)
                .set("updated_at", now),
        )
        .await?;
    if inserted == 0 {
        return Ok(None);
    }
    find_refund(&payment.tenant_key, refund_reference).await
}

/// A refund by reference.
pub(crate) async fn find_refund(
    tenant_key: &str,
    refund_reference: &str,
) -> Result<Option<PaymentRefund>> {
    Ok(table(REFUNDS)
        .filter(
            col("tenant_key").eq(tenant_key.to_owned())
                & col("refund_reference").eq(refund_reference.to_owned()),
        )
        .first::<PaymentRefund>()
        .await?)
}

/// The refunds of a transaction, oldest first.
pub(crate) async fn refunds(payment_id: i64) -> Result<Vec<PaymentRefund>> {
    Ok(table(REFUNDS)
        .filter(col("payment_transaction_id").eq(payment_id))
        .order_by(col("id").asc())
        .get::<PaymentRefund>()
        .await?)
}

/// Update a refund row.
pub(crate) async fn update_refund(id: i64, values: Values) -> Result<()> {
    table(REFUNDS)
        .filter(col("id").eq(id))
        .update(values.set("updated_at", now()))
        .await?;
    Ok(())
}

/// Store a verified webhook; `false` when the same event was stored before (a replay).
pub(crate) async fn insert_receipt(
    tenant_key: &str,
    provider: &str,
    event: &crate::gateway::WebhookEvent,
) -> Result<bool> {
    let now = now();
    let inserted = table(RECEIPTS)
        .insert_or_ignore(
            Values::new()
                .set("tenant_key", tenant_key.to_owned())
                .set("provider", provider.to_owned())
                .set(
                    "event_key",
                    event.event_key.chars().take(191).collect::<String>(),
                )
                .set("status", "received".to_owned())
                .set("reference", event.reference.clone())
                .set("attempts", 0_i64)
                .set("event", to_json_text(event).unwrap_or_default())
                .set("created_at", now)
                .set("updated_at", now),
        )
        .await?;
    Ok(inserted > 0)
}

/// A receipt by its unique key.
pub(crate) async fn find_receipt(
    tenant_key: &str,
    provider: &str,
    event_key: &str,
) -> Result<Option<WebhookReceipt>> {
    let event_key: String = event_key.chars().take(191).collect();
    Ok(table(RECEIPTS)
        .filter(
            col("tenant_key").eq(tenant_key.to_owned())
                & col("provider").eq(provider.to_owned())
                & col("event_key").eq(event_key),
        )
        .first::<WebhookReceipt>()
        .await?)
}

/// A receipt by id.
pub(crate) async fn find_receipt_id(id: i64) -> Result<Option<WebhookReceipt>> {
    Ok(table(RECEIPTS)
        .filter(col("id").eq(id))
        .first::<WebhookReceipt>()
        .await?)
}

/// Receipts that failed (or were never processed) and were last touched before `before`.
pub(crate) async fn retryable_receipts(
    tenant_key: &str,
    before: Timestamp,
    limit: u64,
    max_attempts: i64,
) -> Result<Vec<WebhookReceipt>> {
    Ok(table(RECEIPTS)
        .filter(
            col("tenant_key").eq(tenant_key.to_owned())
                & col("status").is_in(["failed".to_owned(), "received".to_owned()])
                & col("updated_at").lt(before)
                & col("attempts").lt(max_attempts),
        )
        .order_by(col("id").asc())
        .limit(limit)
        .get::<WebhookReceipt>()
        .await?)
}

/// Mark a receipt.
pub(crate) async fn mark_receipt(
    id: i64,
    status: &str,
    reference: Option<&str>,
    error: Option<&str>,
) -> Result<()> {
    let mut values = Values::new()
        .set("status", status.to_owned())
        .set("last_error", error.map(str::to_owned))
        .set("updated_at", now());
    if let Some(reference) = reference {
        values = values.set("reference", reference.to_owned());
    }
    if status == "processed" || status == "ignored" {
        values = values.set("processed_at", now());
    }
    table(RECEIPTS)
        .filter(col("id").eq(id))
        .update(values)
        .await?;
    table(RECEIPTS)
        .filter(col("id").eq(id))
        .increment("attempts", 1_i64)
        .await?;
    Ok(())
}

pub(crate) fn json_text<T: Serialize>(value: &T) -> Option<String> {
    to_json_text(value)
}
