//! The payment tables: rows, decoding, and the queries the payments layer runs.
//!
//! Every lookup is scoped to an owner's `tenant_id` (`""` for the central application), and lookups
//! by a provider's ids are scoped to the provider too, so one tenant's (or provider's) callback can
//! never reach another's transaction.
//!
//! The functions run on the current default connection: [`Payments`](crate::Payments) enters the
//! owner's storage scope (see [`Storage`](crate::config::Storage)) before calling them.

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

/// The intents table.
pub const INTENTS: &str = "payment_intents";
/// The outbox table.
pub const OUTBOX: &str = "payment_outbox";
/// The saved cards table.
pub const CARDS: &str = "payment_saved_cards";
pub(crate) const PROVIDER_CUSTOMERS: &str = "payment_provider_customers";
pub(crate) const QUOTES: &str = "payment_fx_quotes";
/// The payouts table.
pub const PAYOUTS: &str = "payment_payouts";

/// A query on one of the payment tables, on the current default connection (the storage scope's).
pub fn table(name: &str) -> Builder {
    db::table(name)
}

tokio::task_local! {
    static IN_TRANSACTION: ();
}

/// Whether the current task is inside an egypay database transaction (provider calls are
/// refused there).
#[must_use]
pub fn in_transaction() -> bool {
    IN_TRANSACTION.try_with(|()| ()).is_ok()
}

/// Run `callback` in a transaction on the current default connection. Queries built with
/// [`table`] inside it join the transaction. Provider calls inside it are refused (see
/// [`in_transaction`]).
///
/// # Errors
///
/// The callback's error (after rolling back) or a database error.
pub async fn transaction<T, F>(callback: F) -> Result<T>
where
    F: AsyncFnOnce() -> Result<T> + Clone,
{
    // Nested in egypay's own transaction or in the caller's (on this connection): one savepoint.
    // A deadlock cancels the whole transaction, so only the outermost one can run again.
    let attempts = if in_transaction() || db::in_transaction().unwrap_or(false) {
        1
    } else {
        ATTEMPTS
    };
    let mut attempt = 0;
    loop {
        attempt += 1;
        let callback = callback.clone();
        let run = async |_tx: &mut db::Transaction<'_>| -> laravel::Result<T> {
            IN_TRANSACTION
                .scope((), callback())
                .await
                .map_err(laravel::Error::from)
        };
        match db::transaction(run).await.map_err(Error::from) {
            Err(Error::Database {
                retryable: true, ..
            }) if attempt < attempts => {
                // Another transaction won a lock or a snapshot: run again from the start (it
                // re-reads everything under the lock).
                RETRIES.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                tokio::time::sleep(std::time::Duration::from_millis(
                    5 * u64::from(attempt) + rand_jitter(),
                ))
                .await;
            }
            result => return result,
        }
    }
}

/// How many times a transaction runs when the database cancels it (deadlock, busy, …).
const ATTEMPTS: u32 = 8;

static RETRIES: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

/// How many times, in this process, a [`transaction`] ran again because the database cancelled
/// it (a deadlock, a serialization failure, a lock wait timeout or a busy SQLite database). The
/// lock-order tests read it: two transactions that take the same rows in the same order never
/// deadlock, so they never retry.
#[doc(hidden)]
#[must_use]
pub fn transaction_retries() -> u64 {
    RETRIES.load(std::sync::atomic::Ordering::Relaxed)
}

fn rand_jitter() -> u64 {
    u64::from(
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .subsec_nanos()
            % 7,
    )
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
    /// The sync of a payment the central application collected on the tenant's behalf.
    Mirror,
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
            Self::Mirror => "mirror",
        }
    }

    /// The source of a stored name.
    #[must_use]
    pub fn parse(value: &str) -> Option<Self> {
        Some(match value {
            "checkout" => Self::Checkout,
            "webhook" => Self::Webhook,
            "inquiry" => Self::Inquiry,
            "refund" => Self::Refund,
            "void" => Self::Void,
            "capture" => Self::Capture,
            "cancel" => Self::Cancel,
            "manual" => Self::Manual,
            "mirror" => Self::Mirror,
            _ => return None,
        })
    }
}

#[derive(Debug, Clone, db::FromRow)]
pub(crate) struct TransactionRow {
    id: i64,
    tenant_id: String,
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
    intent_id: Option<i64>,
    collector: String,
    beneficiary_id: String,
    mirror_of: Option<String>,
    needs_review: bool,
    review_reason: Option<String>,
    paid_minor: Option<i64>,
    fx_quote_id: Option<i64>,
    base_amount_minor: Option<i64>,
    base_currency: Option<String>,
    routing_rule: Option<String>,
    settled_minor: Option<i64>,
    settled_currency: Option<String>,
    payer_country: Option<String>,
    customer_paid_minor: Option<i64>,
    customer_paid_currency: Option<String>,
    completion_requested_at: Option<Timestamp>,
}

fn money_of(minor: Option<i64>, currency: Option<&str>) -> Option<Money> {
    Some(Money::new(minor?, Currency::new(currency?).ok()?))
}

/// A stored payment.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[non_exhaustive]
pub struct PaymentTransaction {
    /// Row id.
    pub id: i64,
    /// The owner (`""` for the central application).
    pub tenant_id: String,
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
    /// The payment intent this is an attempt of.
    pub intent_id: Option<i64>,
    /// `""` for the owner's own payment; `"central"` for a mirror of a payment the central
    /// application collected on this tenant's behalf (changed only by the sync).
    pub collector: String,
    /// For a central payment collected on a tenant's behalf: the tenant's id.
    pub beneficiary_id: String,
    /// For a mirror: the collecting payment's reference.
    pub mirror_of: Option<String>,
    /// Paid after it failed, expired or was cancelled, or a second paid attempt of an intent: a
    /// person should look at it (likely a refund).
    pub needs_review: bool,
    /// Why it needs review.
    pub review_reason: Option<String>,
    /// The amount the provider reported when it settled.
    pub paid: Option<Money>,
    /// For an attempt in another currency than its intent: the intent amount it collects.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub base_amount: Option<Money>,
    /// The locked exchange-rate quote the amount came from.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub fx_quote_id: Option<i64>,
    /// The route rule that chose this gateway.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub routing_rule: Option<String>,
    /// What the merchant receives, as the provider reported it.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub settled: Option<Money>,
    /// The country of the card or account that paid, as the provider reported it.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub payer_country: Option<String>,
    /// What the customer paid in their own currency, when the provider converted.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub customer_paid: Option<Money>,
    /// When the merchant's completion call (PayPal capture) was claimed.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub completion_requested_at: Option<Timestamp>,
    #[serde(skip)]
    pub(crate) fingerprint: Option<String>,
}

impl PaymentTransaction {
    pub(crate) fn from_row(row: TransactionRow) -> Result<Self> {
        let currency = Currency::new(&row.currency)?;
        let paid = row
            .paid_minor
            .map(|minor| Money::new(minor, currency.clone()));
        Ok(Self {
            id: row.id,
            tenant_id: row.tenant_id,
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
            intent_id: row.intent_id,
            collector: row.collector,
            beneficiary_id: row.beneficiary_id,
            mirror_of: row.mirror_of,
            needs_review: row.needs_review,
            review_reason: row.review_reason,
            paid,
            base_amount: money_of(row.base_amount_minor, row.base_currency.as_deref()),
            fx_quote_id: row.fx_quote_id,
            routing_rule: row.routing_rule,
            settled: money_of(row.settled_minor, row.settled_currency.as_deref()),
            payer_country: row.payer_country,
            customer_paid: money_of(
                row.customer_paid_minor,
                row.customer_paid_currency.as_deref(),
            ),
            completion_requested_at: row.completion_requested_at,
            fingerprint: row.fingerprint,
        })
    }

    /// The owner.
    #[must_use]
    pub fn owner(&self) -> crate::scope::Owner {
        crate::scope::Owner::from_key(&self.tenant_id)
    }

    /// Whether this is a mirror of a payment the central application collected.
    #[must_use]
    pub fn is_mirror(&self) -> bool {
        !self.collector.is_empty()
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
        let asked = self
            .metadata
            .get("egypay_save_card")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        if asked {
            payment.save_card_for = self
                .customer
                .as_ref()
                .and_then(|customer| customer.get("id"))
                .and_then(Value::as_str)
                .filter(|id| !id.is_empty())
                .map(str::to_owned);
        }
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
            "needs_review": self.needs_review,
        })
    }
}

/// A row of the status history.
#[derive(Debug, Clone, PartialEq, Serialize, db::FromRow)]
#[non_exhaustive]
pub struct TransactionEvent {
    /// Row id.
    pub id: i64,
    /// The owner.
    pub tenant_id: String,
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
    /// The owner.
    pub tenant_id: String,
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
    /// For a refund asked in the intent's currency: that amount.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub base_amount_minor: Option<i64>,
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
    /// The owner the webhook URL named.
    pub tenant_id: String,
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
    /// When a request claimed it for processing.
    pub claimed_at: Option<Timestamp>,
    /// How the provider was identified (`route`, or `callback` for the single callback URL).
    pub format: Option<String>,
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
    pub tenant_id: &'a str,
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
    pub intent_id: Option<i64>,
    pub beneficiary_id: &'a str,
    pub routed: Option<&'a RoutedColumns>,
}

/// What a rules-routed attempt records besides a plain one.
#[derive(Debug, Clone, Default)]
pub(crate) struct RoutedColumns {
    pub base_amount: Option<Money>,
    pub fx_quote_id: Option<i64>,
    pub routing_rule: Option<String>,
}

/// Insert a pending transaction; `None` when the reference or idempotency key is taken.
pub(crate) async fn insert_transaction(new: NewTransaction<'_>) -> Result<Option<i64>> {
    let now = now();
    let values = Values::new()
        .set("tenant_id", new.tenant_id.to_owned())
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
        .set("intent_id", new.intent_id)
        .set("collector", String::new())
        .set("beneficiary_id", new.beneficiary_id.to_owned())
        .set("needs_review", false)
        .set("created_at", now)
        .set("updated_at", now);
    let values = match new.routed {
        Some(routed) => values
            .set(
                "base_amount_minor",
                routed.base_amount.as_ref().map(|m| m.minor),
            )
            .set(
                "base_currency",
                routed
                    .base_amount
                    .as_ref()
                    .map(|m| m.currency.code().to_owned()),
            )
            .set("fx_quote_id", routed.fx_quote_id)
            .set("routing_rule", routed.routing_rule.clone()),
        None => values,
    };
    let inserted = table(TRANSACTIONS).insert_or_ignore(values).await?;
    if inserted == 0 {
        return Ok(None);
    }
    let id = table(TRANSACTIONS)
        .filter(
            col("tenant_id").eq(new.tenant_id.to_owned())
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
pub(crate) async fn find(tenant_id: &str, reference: &str) -> Result<Option<PaymentTransaction>> {
    first(table(TRANSACTIONS).filter(
        col("tenant_id").eq(tenant_id.to_owned()) & col("reference").eq(reference.to_owned()),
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
    tenant_id: &str,
    key: &str,
) -> Result<Option<PaymentTransaction>> {
    first(table(TRANSACTIONS).filter(
        col("tenant_id").eq(tenant_id.to_owned()) & col("idempotency_key").eq(key.to_owned()),
    ))
    .await
}

/// A transaction a provider callback names, scoped to the owner **and** the provider, among the
/// owner's own payments (never a mirror): by your reference, else the provider's payment id, else
/// its transaction id.
pub(crate) async fn find_for_provider(
    tenant_id: &str,
    provider: &str,
    reference: Option<&str>,
    provider_reference: Option<&str>,
    transaction_id: Option<&str>,
) -> Result<Option<PaymentTransaction>> {
    let scope = col("tenant_id").eq(tenant_id.to_owned())
        & col("provider").eq(provider.to_owned())
        & col("collector").eq(String::new());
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

/// Update a transaction row only while its status is still `from`; `false` when another writer
/// changed it first (nothing was written).
pub(crate) async fn update_if_status(id: i64, from: PaymentStatus, values: Values) -> Result<bool> {
    let updated = table(TRANSACTIONS)
        .filter(col("id").eq(id) & col("status").eq(from.as_str().to_owned()))
        .update(values.set("updated_at", now()))
        .await?;
    Ok(updated == 1)
}

/// Claim the completion call of an open attempt (unclaimed, or claimed more than
/// `stale_seconds` ago by a request that died). Whether this request won.
pub(crate) async fn claim_completion(id: i64, stale_seconds: i64) -> Result<bool> {
    let now = now();
    let stale = now - laravel::time::SignedDuration::from_secs(stale_seconds);
    let updated = table(TRANSACTIONS)
        .filter(
            col("id").eq(id)
                & col("status").is_in(vec![
                    PaymentStatus::Pending.as_str().to_owned(),
                    PaymentStatus::RequiresAction.as_str().to_owned(),
                ])
                & (col("completion_requested_at").is_null()
                    | col("completion_requested_at").lt(stale)),
        )
        .update(
            Values::new()
                .set("completion_requested_at", now)
                .set("updated_at", now),
        )
        .await?;
    Ok(updated == 1)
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
pub(crate) async fn delete_by_idempotency_key(tenant_id: &str, key: &str) -> Result<()> {
    if let Some(payment) = find_by_idempotency_key(tenant_id, key).await? {
        delete(payment.id).await?;
    }
    Ok(())
}

/// Append a history row; returns its id.
pub(crate) async fn record_event(
    id: i64,
    from: Option<PaymentStatus>,
    to: PaymentStatus,
    source: Source,
    raw_status: Option<&str>,
    note: Option<&str>,
    payload: &Value,
) -> Result<i64> {
    let tenant_id = table(TRANSACTIONS)
        .filter(col("id").eq(id))
        .value::<String>("tenant_id")
        .await?
        .unwrap_or_default();
    let created = now();
    table(EVENTS)
        .insert(
            Values::new()
                .set("tenant_id", tenant_id)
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
                .set("created_at", created),
        )
        .await?;
    Ok(table(EVENTS)
        .filter(col("payment_transaction_id").eq(id))
        .order_by(col("id").desc())
        .value::<i64>("id")
        .await?
        .unwrap_or_default())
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
    tenant_id: Option<&str>,
) -> Result<Vec<PaymentTransaction>> {
    let open: Vec<String> = [PaymentStatus::Pending, PaymentStatus::RequiresAction]
        .iter()
        .map(|status| status.as_str().to_owned())
        .collect();
    let rows = table(TRANSACTIONS)
        .filter(
            col("status").is_in(open)
                & col("updated_at").lt(before)
                & col("created_at").gt(not_before)
                & col("collector").eq(String::new()),
        )
        .when_some(tenant_id.map(str::to_owned), |query, key| {
            query.filter(col("tenant_id").eq(key))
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
                .set("tenant_id", payment.tenant_id.clone())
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
    find_refund(&payment.tenant_id, refund_reference).await
}

/// A refund by reference.
pub(crate) async fn find_refund(
    tenant_id: &str,
    refund_reference: &str,
) -> Result<Option<PaymentRefund>> {
    Ok(table(REFUNDS)
        .filter(
            col("tenant_id").eq(tenant_id.to_owned())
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
    tenant_id: &str,
    provider: &str,
    event: &crate::gateway::WebhookEvent,
    format: &str,
) -> Result<bool> {
    let now = now();
    let inserted = table(RECEIPTS)
        .insert_or_ignore(
            Values::new()
                .set("tenant_id", tenant_id.to_owned())
                .set("provider", provider.to_owned())
                .set(
                    "event_key",
                    event.event_key.chars().take(191).collect::<String>(),
                )
                .set("status", "received".to_owned())
                .set("reference", event.reference.clone())
                .set("attempts", 0_i64)
                .set("event", to_json_text(event).unwrap_or_default())
                .set("format", format.to_owned())
                .set("created_at", now)
                .set("updated_at", now),
        )
        .await?;
    Ok(inserted > 0)
}

/// A receipt by its unique key.
pub(crate) async fn find_receipt(
    tenant_id: &str,
    provider: &str,
    event_key: &str,
) -> Result<Option<WebhookReceipt>> {
    let event_key: String = event_key.chars().take(191).collect();
    Ok(table(RECEIPTS)
        .filter(
            col("tenant_id").eq(tenant_id.to_owned())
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
    tenant_id: &str,
    before: Timestamp,
    limit: u64,
    max_attempts: i64,
) -> Result<Vec<WebhookReceipt>> {
    Ok(table(RECEIPTS)
        .filter(
            col("tenant_id").eq(tenant_id.to_owned())
                & (col("status").is_in(["failed".to_owned(), "received".to_owned()])
                    | (col("status").eq("processing".to_owned()) & col("claimed_at").lt(before)))
                & col("updated_at").lt(before)
                & col("attempts").lt(max_attempts),
        )
        .order_by(col("id").asc())
        .limit(limit)
        .get::<WebhookReceipt>()
        .await?)
}

/// Claim a receipt for processing: exactly one concurrent caller gets `true`. A receipt claimed
/// more than `stale_seconds` ago (a crashed worker) can be claimed again.
pub(crate) async fn claim_receipt(id: i64, stale_seconds: i64) -> Result<bool> {
    let now = now();
    let stale = now - laravel::time::SignedDuration::from_secs(stale_seconds);
    let claimed = table(RECEIPTS)
        .filter(
            col("id").eq(id)
                & (col("status").is_in(["received".to_owned(), "failed".to_owned()])
                    | (col("status").eq("processing".to_owned()) & col("claimed_at").lt(stale))),
        )
        .update(
            Values::new()
                .set("status", "processing".to_owned())
                .set("claimed_at", now)
                .set("updated_at", now),
        )
        .await?;
    Ok(claimed == 1)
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

// ---------------------------------------------------------------------------------------------
// Outbox

/// An outbox row: events (or a mirror sync) waiting for delivery.
#[derive(Debug, Clone, PartialEq, Serialize, db::FromRow)]
#[non_exhaustive]
pub struct OutboxEntry {
    /// Row id.
    pub id: i64,
    /// The owner of the payment.
    pub tenant_id: String,
    /// The payment.
    pub payment_transaction_id: i64,
    /// `status_changed`, `amount_mismatch`, `needs_review` or `mirror`.
    pub kind: String,
    /// Unique per owner: one row per change.
    pub dedupe_key: String,
    /// What to deliver (JSON).
    pub payload: String,
    /// `pending`, `delivering`, `delivered` or `failed`.
    pub status: String,
    /// Delivery attempts.
    pub attempts: i64,
    /// The last delivery error.
    pub last_error: Option<String>,
    /// When a deliverer claimed it.
    pub claimed_at: Option<Timestamp>,
    /// When it was delivered.
    pub delivered_at: Option<Timestamp>,
    /// Created.
    pub created_at: Option<Timestamp>,
    /// Updated.
    pub updated_at: Option<Timestamp>,
}

/// Write an outbox row (inside the settlement transaction); its id, or `None` when the same
/// change was written before.
pub(crate) async fn insert_outbox(
    tenant_id: &str,
    payment_id: i64,
    kind: &str,
    dedupe_key: &str,
    payload: &Value,
) -> Result<Option<i64>> {
    let now = now();
    let inserted = table(OUTBOX)
        .insert_or_ignore(
            Values::new()
                .set("tenant_id", tenant_id.to_owned())
                .set("payment_transaction_id", payment_id)
                .set("kind", kind.to_owned())
                .set("dedupe_key", dedupe_key.to_owned())
                .set("payload", to_json_text(payload).unwrap_or_default())
                .set("status", "pending".to_owned())
                .set("attempts", 0_i64)
                .set("created_at", now)
                .set("updated_at", now),
        )
        .await?;
    if inserted == 0 {
        return Ok(None);
    }
    Ok(table(OUTBOX)
        .filter(
            col("tenant_id").eq(tenant_id.to_owned()) & col("dedupe_key").eq(dedupe_key.to_owned()),
        )
        .value::<i64>("id")
        .await?)
}

/// Claim an outbox row for delivery (exactly one caller gets it); a row claimed more than
/// `stale_seconds` ago can be claimed again.
pub(crate) async fn claim_outbox(id: i64, stale_seconds: i64) -> Result<Option<OutboxEntry>> {
    let now = now();
    let stale = now - laravel::time::SignedDuration::from_secs(stale_seconds);
    let claimed = table(OUTBOX)
        .filter(
            col("id").eq(id)
                & (col("status").eq("pending".to_owned())
                    | (col("status").eq("delivering".to_owned()) & col("claimed_at").lt(stale))),
        )
        .update(
            Values::new()
                .set("status", "delivering".to_owned())
                .set("claimed_at", now)
                .set("updated_at", now),
        )
        .await?;
    if claimed != 1 {
        return Ok(None);
    }
    Ok(table(OUTBOX)
        .filter(col("id").eq(id))
        .first::<OutboxEntry>()
        .await?)
}

/// Record the outcome of a delivery.
pub(crate) async fn finish_outbox(id: i64, error: Option<&str>, max_attempts: i64) -> Result<()> {
    let now = now();
    let row = table(OUTBOX)
        .filter(col("id").eq(id))
        .first::<OutboxEntry>()
        .await?;
    let attempts = row.map_or(0, |row| row.attempts) + 1;
    let values = match error {
        None => Values::new()
            .set("status", "delivered".to_owned())
            .set("delivered_at", now)
            .set("last_error", None::<String>),
        Some(error) => Values::new()
            .set(
                "status",
                if attempts >= max_attempts {
                    "failed"
                } else {
                    "pending"
                }
                .to_owned(),
            )
            .set("last_error", error.to_owned()),
    };
    table(OUTBOX)
        .filter(col("id").eq(id))
        .update(values.set("attempts", attempts).set("updated_at", now))
        .await?;
    Ok(())
}

/// Undelivered outbox rows of an owner (`None`: every owner) last touched before `before`.
pub(crate) async fn pending_outbox(
    tenant_id: Option<&str>,
    before: Timestamp,
    limit: u64,
) -> Result<Vec<OutboxEntry>> {
    Ok(table(OUTBOX)
        .filter(
            col("status").is_in(["pending".to_owned(), "delivering".to_owned()])
                & col("updated_at").lt(before),
        )
        .when_some(tenant_id.map(str::to_owned), |query, key| {
            query.filter(col("tenant_id").eq(key))
        })
        .order_by(col("id").asc())
        .limit(limit)
        .get::<OutboxEntry>()
        .await?)
}

/// The outbox rows of a payment, oldest first.
pub(crate) async fn outbox_for(payment_id: i64) -> Result<Vec<OutboxEntry>> {
    Ok(table(OUTBOX)
        .filter(col("payment_transaction_id").eq(payment_id))
        .order_by(col("id").asc())
        .get::<OutboxEntry>()
        .await?)
}

/// Flag a payment for review.
pub(crate) async fn flag_review(id: i64, reason: &str) -> Result<()> {
    update(
        id,
        Values::new()
            .set("needs_review", true)
            .set("review_reason", reason.to_owned()),
    )
    .await
}

// ---------------------------------------------------------------------------------------------
// Mirrors (payments the central application collected on a tenant's behalf)

/// The mirror of central payment `reference` in the current owner's table.
pub(crate) async fn find_mirror(
    tenant_id: &str,
    reference: &str,
) -> Result<Option<PaymentTransaction>> {
    first(table(TRANSACTIONS).filter(
        col("tenant_id").eq(tenant_id.to_owned())
            & col("reference").eq(reference.to_owned())
            & col("collector").eq("central".to_owned()),
    ))
    .await
}

/// Insert the mirror of `central` for tenant `tenant_id` (pending; the sync applies the status).
pub(crate) async fn insert_mirror(tenant_id: &str, central: &PaymentTransaction) -> Result<()> {
    let now = now();
    table(TRANSACTIONS)
        .insert_or_ignore(
            Values::new()
                .set("tenant_id", tenant_id.to_owned())
                .set("provider", central.provider.clone())
                .set("driver", central.driver.clone())
                .set("reference", central.reference.clone())
                .set("provider_reference", central.provider_reference.clone())
                .set("transaction_id", central.transaction_id.clone())
                .set("amount_minor", central.amount.minor)
                .set("refunded_minor", 0_i64)
                .set("currency", central.amount.currency.code().to_owned())
                .set("status", PaymentStatus::Pending.as_str().to_owned())
                .set("method", central.method.as_ref().and_then(to_json_text))
                .set("description", central.description.clone())
                .set("action", central.action.as_ref().and_then(to_json_text))
                .set("customer", central.customer.as_ref().and_then(to_json_text))
                .set("metadata", to_json_text(&central.metadata))
                .set("collector", "central".to_owned())
                .set("beneficiary_id", String::new())
                .set("mirror_of", Some(central.reference.clone()))
                .set("needs_review", false)
                .set("created_at", now)
                .set("updated_at", now),
        )
        .await?;
    Ok(())
}

// ---------------------------------------------------------------------------------------------
// Intents

#[derive(Debug, Clone, db::FromRow)]
pub(crate) struct IntentRow {
    id: i64,
    tenant_id: String,
    reference: String,
    idempotency_key: Option<String>,
    fingerprint: Option<String>,
    amount_minor: i64,
    currency: String,
    status: String,
    description: Option<String>,
    customer: Option<String>,
    items: Option<String>,
    metadata: Option<String>,
    options: Option<String>,
    beneficiary_id: String,
    paid_transaction_id: Option<i64>,
    paid_at: Option<Timestamp>,
    created_at: Option<Timestamp>,
    updated_at: Option<Timestamp>,
    routing_decision: Option<String>,
    rules_hash: Option<String>,
    country: Option<String>,
    context: Option<String>,
}

/// A payment intent: what is to be paid, before a gateway is chosen. Every gateway attempt is a
/// [`PaymentTransaction`] with this intent's id.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[non_exhaustive]
pub struct PaymentIntent {
    /// Row id.
    pub id: i64,
    /// The owner (`""` for the central application).
    pub tenant_id: String,
    /// Your reference (`pi_…`, unguessable).
    pub reference: String,
    /// The idempotency key it was created with.
    pub idempotency_key: Option<String>,
    /// The amount.
    pub amount: Money,
    /// `open`, `paid` or `cancelled`.
    pub status: String,
    /// The description sent to gateways.
    pub description: Option<String>,
    /// The customer.
    pub customer: Option<Value>,
    /// The items.
    pub items: Value,
    /// Your metadata.
    pub metadata: Map<String, Value>,
    /// The checkout request every attempt starts from.
    #[serde(skip)]
    pub(crate) template: Value,
    /// For a central intent collected on a tenant's behalf: the tenant.
    pub beneficiary_id: String,
    /// The attempt that paid it.
    pub paid_transaction_id: Option<i64>,
    /// When it was paid.
    pub paid_at: Option<Timestamp>,
    /// Created.
    pub created_at: Option<Timestamp>,
    /// Updated.
    pub updated_at: Option<Timestamp>,
    /// The hash of the routing rules its decision was taken with (`None`: no rules applied).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub rules_hash: Option<String>,
    /// The resolved customer country.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub country: Option<String>,
    /// The stored routing plan (steps 1–3 of the evaluation), with its trace.
    #[serde(skip)]
    pub(crate) routing_decision: Option<Value>,
    /// The routing context, redacted.
    #[serde(skip)]
    pub(crate) context: Option<Value>,
    #[serde(skip)]
    pub(crate) fingerprint: Option<String>,
}

impl PaymentIntent {
    fn from_row(row: IntentRow) -> Result<Self> {
        Ok(Self {
            id: row.id,
            tenant_id: row.tenant_id,
            reference: row.reference,
            idempotency_key: row.idempotency_key,
            amount: Money::new(row.amount_minor, Currency::new(&row.currency)?),
            status: row.status,
            description: row.description,
            customer: from_json_text(row.customer.as_deref()),
            items: from_json_text(row.items.as_deref()).unwrap_or(Value::Null),
            metadata: from_json_text(row.metadata.as_deref()).unwrap_or_default(),
            template: from_json_text(row.options.as_deref()).unwrap_or(Value::Null),
            beneficiary_id: row.beneficiary_id,
            paid_transaction_id: row.paid_transaction_id,
            paid_at: row.paid_at,
            created_at: row.created_at,
            updated_at: row.updated_at,
            rules_hash: row.rules_hash,
            country: row.country,
            routing_decision: from_json_text(row.routing_decision.as_deref()),
            context: from_json_text(row.context.as_deref()),
            fingerprint: row.fingerprint,
        })
    }

    /// Whether more attempts may start (not paid, not cancelled).
    #[must_use]
    pub fn is_open(&self) -> bool {
        self.status == "open"
    }

    /// The JSON a frontend reads.
    #[must_use]
    pub fn to_frontend(&self) -> Value {
        serde_json::json!({
            "reference": self.reference,
            "status": self.status,
            "amount": self.amount.to_decimal_string(),
            "amount_minor": self.amount.minor,
            "currency": self.amount.currency.code(),
        })
    }
}

/// A new intent row.
pub(crate) struct NewIntent<'a> {
    pub tenant_id: &'a str,
    pub reference: &'a str,
    pub idempotency_key: Option<&'a str>,
    pub fingerprint: &'a str,
    pub amount: &'a Money,
    pub description: Option<&'a str>,
    pub customer: &'a Value,
    pub items: &'a Value,
    pub metadata: &'a Map<String, Value>,
    pub template: &'a Value,
    pub beneficiary_id: &'a str,
}

/// Insert an open intent; `None` when the reference or idempotency key is taken.
pub(crate) async fn insert_intent(new: NewIntent<'_>) -> Result<Option<PaymentIntent>> {
    let now = now();
    let inserted = table(INTENTS)
        .insert_or_ignore(
            Values::new()
                .set("tenant_id", new.tenant_id.to_owned())
                .set("reference", new.reference.to_owned())
                .set("idempotency_key", new.idempotency_key.map(str::to_owned))
                .set("fingerprint", new.fingerprint.to_owned())
                .set("amount_minor", new.amount.minor)
                .set("currency", new.amount.currency.code().to_owned())
                .set("status", "open".to_owned())
                .set("description", new.description.map(str::to_owned))
                .set("customer", to_json_text(new.customer))
                .set("items", to_json_text(new.items))
                .set("metadata", to_json_text(new.metadata))
                .set("options", to_json_text(new.template))
                .set("beneficiary_id", new.beneficiary_id.to_owned())
                .set("created_at", now)
                .set("updated_at", now),
        )
        .await?;
    if inserted == 0 {
        return Ok(None);
    }
    find_intent(new.tenant_id, new.reference).await
}

async fn first_intent(builder: Builder) -> Result<Option<PaymentIntent>> {
    match builder.first::<IntentRow>().await? {
        Some(row) => PaymentIntent::from_row(row).map(Some),
        None => Ok(None),
    }
}

/// An intent by reference within an owner.
pub(crate) async fn find_intent(tenant_id: &str, reference: &str) -> Result<Option<PaymentIntent>> {
    first_intent(table(INTENTS).filter(
        col("tenant_id").eq(tenant_id.to_owned()) & col("reference").eq(reference.to_owned()),
    ))
    .await
}

/// An intent by id.
pub(crate) async fn find_intent_id(id: i64) -> Result<Option<PaymentIntent>> {
    first_intent(table(INTENTS).filter(col("id").eq(id))).await
}

/// An intent by idempotency key within an owner.
pub(crate) async fn find_intent_by_key(
    tenant_id: &str,
    key: &str,
) -> Result<Option<PaymentIntent>> {
    first_intent(table(INTENTS).filter(
        col("tenant_id").eq(tenant_id.to_owned()) & col("idempotency_key").eq(key.to_owned()),
    ))
    .await
}

/// An intent by id, locked until the surrounding transaction ends.
///
/// A transaction that locks an attempt of the intent too locks the attempt first ([`lock`]): the
/// global lock order is attempt, then intent.
pub(crate) async fn lock_intent(id: i64) -> Result<PaymentIntent> {
    first_intent(table(INTENTS).filter(col("id").eq(id)).lock_for_update())
        .await?
        .ok_or_else(|| Error::NotFound(format!("payment intent #{id}")))
}

/// Record `transaction_id` as the attempt that paid intent `id`, unless another attempt already
/// did (a conditional update, so concurrent attempts can't both win). Whether this one won.
pub(crate) async fn claim_intent_paid(id: i64, transaction_id: i64) -> Result<bool> {
    let now = now();
    let updated = table(INTENTS)
        .filter(col("id").eq(id) & col("paid_transaction_id").is_null())
        .update(
            Values::new()
                .set("status", "paid".to_owned())
                .set("paid_transaction_id", transaction_id)
                .set("paid_at", now)
                .set("updated_at", now),
        )
        .await?;
    Ok(updated > 0)
}

/// Update an intent row.
pub(crate) async fn update_intent(id: i64, values: Values) -> Result<u64> {
    Ok(table(INTENTS)
        .filter(col("id").eq(id))
        .update(values.set("updated_at", now()))
        .await?)
}

/// The attempts of an intent, oldest first.
pub(crate) async fn attempts(intent_id: i64) -> Result<Vec<PaymentTransaction>> {
    let rows = table(TRANSACTIONS)
        .filter(col("intent_id").eq(intent_id))
        .order_by(col("id").asc())
        .get::<TransactionRow>()
        .await?;
    rows.into_iter().map(PaymentTransaction::from_row).collect()
}
