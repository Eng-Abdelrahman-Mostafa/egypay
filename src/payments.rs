//! Stored payments: checkout with idempotency, settlement with amount checks, refunds, voids,
//! captures, cancellations, inquiries and reconciliation.
//!
//! Every status change runs in a database transaction under a row lock, follows the monotonic
//! status machine ([`PaymentStatus::can_transition_to`]), appends a history row and dispatches
//! the payment events after the commit.

use laravel::db::Values;
use laravel::time::{SignedDuration, Timestamp};
use serde_json::Value;
use sha2::{Digest as _, Sha256};

use crate::checkout::{Checkout, CheckoutRequest};
use crate::credentials::current_scope;
use crate::error::{Error, Operation, Result};
use crate::events::{AmountMismatch, Pending, Queued};
use crate::gateway::{
    Inquiry, OperationResult, OperationStatus, RefundRequest, WebhookEvent, WebhookKind,
};
use crate::manager::{Driver, Egypay};
use crate::method::PaymentMethod;
use crate::money::Money;
use crate::status::PaymentStatus;
use crate::store::{
    self, NewTransaction, PaymentRefund, PaymentTransaction, Source, TransactionEvent,
};

/// A started (or, for a repeated idempotency key, the first) checkout.
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct StartedPayment {
    /// The stored payment.
    pub payment: PaymentTransaction,
    /// What the frontend does next.
    pub checkout: Checkout,
    /// `true` when the idempotency key was seen before and the provider was not called again.
    pub replayed: bool,
}

impl StartedPayment {
    /// The JSON frontends read (see [`Checkout::to_frontend`]).
    #[must_use]
    pub fn to_frontend(&self) -> Value {
        self.checkout.to_frontend()
    }
}

/// The result of [`Payments::reconcile`].
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct ReconcileReport {
    /// Payments inquired.
    pub checked: usize,
    /// Payments whose status changed.
    pub changed: usize,
    /// Payments whose inquiry failed, with the error.
    pub failed: Vec<(String, String)>,
}

/// A status report to apply to a stored payment.
#[derive(Debug, Clone)]
pub(crate) struct Update {
    pub status: PaymentStatus,
    pub raw_status: Option<String>,
    pub amount: Option<Money>,
    pub refunded: Option<Money>,
    pub provider_reference: Option<String>,
    pub transaction_id: Option<String>,
    pub method: Option<PaymentMethod>,
    pub payload: Value,
    pub source: Source,
    pub note: Option<String>,
}

impl Update {
    pub(crate) fn status(status: PaymentStatus, source: Source) -> Self {
        Self {
            status,
            raw_status: None,
            amount: None,
            refunded: None,
            provider_reference: None,
            transaction_id: None,
            method: None,
            payload: Value::Null,
            source,
            note: None,
        }
    }

    pub(crate) fn from_inquiry(inquiry: Inquiry) -> Self {
        Self {
            status: inquiry.status,
            raw_status: Some(inquiry.raw_status),
            amount: inquiry.amount,
            refunded: inquiry.refunded,
            provider_reference: inquiry.provider_reference,
            transaction_id: inquiry.transaction_id,
            method: inquiry.method,
            payload: inquiry.raw,
            source: Source::Inquiry,
            note: None,
        }
    }

    pub(crate) fn from_webhook(event: &WebhookEvent) -> Self {
        // A refund or void event's amount is the refund's, not the payment's: it is checked
        // only for payment events. A full refund settles the refunded total.
        let payment_event = event.kind == WebhookKind::Payment;
        Self {
            status: event.status,
            raw_status: Some(event.raw_status.clone()),
            amount: if payment_event {
                event.amount.clone()
            } else {
                None
            },
            refunded: None,
            provider_reference: event.provider_reference.clone(),
            transaction_id: event.transaction_id.clone(),
            method: event.method.clone(),
            payload: event.raw.clone(),
            source: Source::Webhook,
            note: None,
        }
    }
}

/// What applying an update did.
#[derive(Debug, Clone)]
pub(crate) struct Applied {
    pub payment: PaymentTransaction,
    pub changed: bool,
    pub mismatch: bool,
}

/// The tenant key of the current scope (`""` outside a tenant).
pub(crate) fn tenant_key() -> String {
    current_scope().unwrap_or_default()
}

fn fingerprint(provider: &str, request: &CheckoutRequest) -> String {
    let methods: Vec<&str> = request.methods.iter().map(PaymentMethod::kind).collect();
    let text = format!(
        "{provider}|{}|{}|{}",
        request.amount.minor,
        request.amount.currency.code(),
        methods.join(",")
    );
    hex::encode(Sha256::digest(text.as_bytes()))
}

fn timestamp_column(status: PaymentStatus) -> Option<&'static str> {
    match status {
        PaymentStatus::Authorized => Some("authorized_at"),
        PaymentStatus::Paid => Some("paid_at"),
        PaymentStatus::Failed => Some("failed_at"),
        PaymentStatus::Refunded | PaymentStatus::PartiallyRefunded => Some("refunded_at"),
        PaymentStatus::Voided => Some("voided_at"),
        PaymentStatus::Expired => Some("expired_at"),
        PaymentStatus::Cancelled => Some("cancelled_at"),
        PaymentStatus::Pending | PaymentStatus::RequiresAction => None,
    }
}

fn refund_status(refunded_minor: i64, amount_minor: i64) -> PaymentStatus {
    if refunded_minor >= amount_minor {
        PaymentStatus::Refunded
    } else {
        PaymentStatus::PartiallyRefunded
    }
}

/// Stored payments over the [`Egypay`] drivers.
///
/// ```no_run
/// # async fn run() -> egypay::Result<()> {
/// use egypay::{CheckoutRequest, Money, payments::Payments};
///
/// let payments = Payments::current().await?;
/// let started = payments
///     .checkout("paymob", CheckoutRequest::new(Money::egp(150_00)).idempotency_key("order-42"))
///     .await?;
/// let json = started.to_frontend(); // {"link": "https://…", "reference": "pay_…", …}
/// # let _ = json;
/// # Ok(()) }
/// ```
#[derive(Clone)]
pub struct Payments {
    egypay: Egypay,
}

impl std::fmt::Debug for Payments {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Payments").finish_non_exhaustive()
    }
}

impl Payments {
    /// Payments over `egypay`.
    #[must_use]
    pub const fn new(egypay: Egypay) -> Self {
        Self { egypay }
    }

    /// Payments over the application's [`Egypay`] (registered by the service provider).
    ///
    /// # Errors
    ///
    /// When the manager isn't registered.
    pub async fn current() -> Result<Self> {
        Ok(Self::new(Egypay::clone(
            &*laravel::resolve::<Egypay>().await?,
        )))
    }

    /// The manager.
    #[must_use]
    pub const fn egypay(&self) -> &Egypay {
        &self.egypay
    }

    fn url(&self, kind: &str, provider: &str) -> String {
        let config = self.egypay.config();
        let mut url = format!(
            "{}/{}/{kind}/{provider}",
            config.app_url.trim_end_matches('/'),
            config.prefix
        );
        if let Some(tenant) = current_scope() {
            url.push('/');
            url.push_str(&tenant);
        }
        url
    }

    /// The webhook URL for `provider` in the current scope (with the tenant segment inside a
    /// tenant).
    #[must_use]
    pub fn webhook_url(&self, provider: &str) -> String {
        self.url("webhooks", provider)
    }

    /// The return URL for `provider` in the current scope.
    #[must_use]
    pub fn return_url(&self, provider: &str) -> String {
        self.url("return", provider)
    }

    async fn driver(&self, provider: &str) -> Result<Driver> {
        self.egypay.driver(provider).await
    }

    /// Start a payment with `provider` and store it.
    ///
    /// The webhook and return URLs default to egypay's routes. With an idempotency key, a repeat
    /// returns the stored checkout without calling the provider (`replayed`), and a key reused for
    /// a different provider, amount, currency or method is [`Error::IdempotencyConflict`]. A
    /// failed attempt can be retried with the same key.
    ///
    /// # Errors
    ///
    /// Validation, driver, provider and database errors.
    pub async fn checkout(
        &self,
        provider: &str,
        mut request: CheckoutRequest,
    ) -> Result<StartedPayment> {
        request.validate()?;
        let driver = self.driver(provider).await?;
        let tenant = tenant_key();
        let fingerprint = fingerprint(provider, &request);

        if let Some(key) = request.idempotency_key.clone()
            && let Some(existing) = store::find_by_idempotency_key(&tenant, &key).await?
        {
            match self.replay(existing, &fingerprint, &key).await? {
                Some(started) => return Ok(started),
                None => store::delete_by_idempotency_key(&tenant, &key).await?,
            }
        }

        if request.webhook_url.is_none() {
            request.webhook_url = Some(self.webhook_url(provider));
        }
        if request.return_url.is_none() {
            request.return_url = Some(self.return_url(provider));
        }

        let customer = serde_json::to_value(&request.customer).unwrap_or(Value::Null);
        let reserved = store::insert_transaction(NewTransaction {
            tenant_key: &tenant,
            provider,
            driver: &driver.config().driver,
            reference: &request.reference,
            idempotency_key: request.idempotency_key.as_deref(),
            fingerprint: &fingerprint,
            amount: &request.amount,
            method: request.primary_method(),
            description: request.description.as_deref(),
            customer: &customer,
            metadata: &request.metadata,
        })
        .await?;
        let Some(id) = reserved else {
            // Lost a race on the idempotency key, or the reference is taken.
            if let Some(key) = request.idempotency_key.as_deref()
                && let Some(existing) = store::find_by_idempotency_key(&tenant, key).await?
                && let Some(started) = self.replay(existing, &fingerprint, key).await?
            {
                return Ok(started);
            }
            return Err(Error::InvalidRequest(format!(
                "payment reference `{}` is already used",
                request.reference
            )));
        };

        let checkout = match driver.checkout(&request).await {
            Ok(checkout) => checkout,
            Err(error) => {
                let message = error.to_string();
                store::transaction(async || {
                    store::update(
                        id,
                        Values::new()
                            .set("status", PaymentStatus::Failed.as_str().to_owned())
                            .set("failed_at", store::now())
                            .set("last_error", message.clone()),
                    )
                    .await?;
                    store::record_event(
                        id,
                        Some(PaymentStatus::Pending),
                        PaymentStatus::Failed,
                        Source::Checkout,
                        None,
                        Some(&message),
                        &Value::Null,
                    )
                    .await
                })
                .await?;
                return Err(error);
            }
        };

        store::transaction(async || {
            store::update(
                id,
                Values::new()
                    .set("provider_reference", checkout.provider_reference.clone())
                    .set("status", checkout.status.as_str().to_owned())
                    .set("action", store::json_text(&checkout.action))
                    .set("raw_request", store::json_text(&checkout.raw_request))
                    .set("raw_response", store::json_text(&checkout.raw_response)),
            )
            .await?;
            store::record_event(
                id,
                None,
                checkout.status,
                Source::Checkout,
                None,
                None,
                &Value::Null,
            )
            .await
        })
        .await?;
        let payment = store::find_id(id)
            .await?
            .ok_or_else(|| Error::NotFound(format!("payment `{}`", request.reference)))?;
        tracing::info!(
            provider,
            reference = %payment.reference,
            status = %payment.status,
            "egypay checkout stored"
        );
        Ok(StartedPayment {
            payment,
            checkout,
            replayed: false,
        })
    }

    /// The stored checkout for a repeated idempotency key; `None` when the first attempt failed
    /// before reaching the provider (the caller deletes it and tries again).
    async fn replay(
        &self,
        existing: PaymentTransaction,
        fingerprint: &str,
        key: &str,
    ) -> Result<Option<StartedPayment>> {
        if existing.fingerprint.as_deref() != Some(fingerprint) {
            return Err(Error::IdempotencyConflict(key.to_owned()));
        }
        let Some(action) = existing.action.clone() else {
            if existing.status == PaymentStatus::Failed {
                return Ok(None);
            }
            return Err(Error::InvalidState {
                reference: existing.reference.clone(),
                status: "being created".into(),
                operation: "checked out again".into(),
            });
        };
        let checkout = Checkout {
            provider: existing.provider.clone(),
            reference: existing.reference.clone(),
            provider_reference: existing.provider_reference.clone(),
            status: existing.status,
            action,
            amount: existing.amount.clone(),
            raw_request: existing.raw_request.clone(),
            raw_response: existing.raw_response.clone(),
        };
        Ok(Some(StartedPayment {
            payment: existing,
            checkout,
            replayed: true,
        }))
    }

    /// A payment of the current scope by reference.
    ///
    /// # Errors
    ///
    /// Database errors.
    pub async fn find(&self, reference: &str) -> Result<Option<PaymentTransaction>> {
        store::find(&tenant_key(), reference).await
    }

    /// A payment of the current scope by reference, or [`Error::NotFound`].
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`] and database errors.
    pub async fn find_or_fail(&self, reference: &str) -> Result<PaymentTransaction> {
        self.find(reference)
            .await?
            .ok_or_else(|| Error::NotFound(format!("payment `{reference}`")))
    }

    /// A payment's status history, oldest first.
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`] and database errors.
    pub async fn history(&self, reference: &str) -> Result<Vec<TransactionEvent>> {
        let payment = self.find_or_fail(reference).await?;
        store::events(payment.id).await
    }

    /// A payment's refunds, oldest first.
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`] and database errors.
    pub async fn refunds(&self, reference: &str) -> Result<Vec<PaymentRefund>> {
        let payment = self.find_or_fail(reference).await?;
        store::refunds(payment.id).await
    }

    /// Ask the provider for the payment's state and apply it (with the amount check).
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`], driver, provider and database errors.
    pub async fn sync(&self, reference: &str) -> Result<PaymentTransaction> {
        let payment = self.find_or_fail(reference).await?;
        Ok(self.sync_payment(&payment).await?.payment)
    }

    /// Store the provider ids a verified webhook carries when the payment has none yet (some
    /// providers' inquiries need the id only the callback reveals), and return the payment.
    pub(crate) async fn remember_ids(
        &self,
        payment: &PaymentTransaction,
        provider_reference: Option<&str>,
        transaction_id: Option<&str>,
    ) -> Result<PaymentTransaction> {
        let mut values = Values::new();
        let mut touched = false;
        if payment.provider_reference.is_none()
            && let Some(reference) = provider_reference.filter(|r| !r.is_empty())
        {
            values = values.set("provider_reference", reference.to_owned());
            touched = true;
        }
        if payment.transaction_id.is_none()
            && let Some(id) = transaction_id.filter(|t| !t.is_empty())
        {
            values = values.set("transaction_id", id.to_owned());
            touched = true;
        }
        if !touched {
            return Ok(payment.clone());
        }
        store::update(payment.id, values).await?;
        store::find_id(payment.id)
            .await?
            .ok_or_else(|| Error::NotFound(format!("payment #{}", payment.id)))
    }

    pub(crate) async fn sync_payment(&self, payment: &PaymentTransaction) -> Result<Applied> {
        let driver = self.driver(&payment.provider).await?;
        let inquiry = driver.inquire(&payment.payment_ref()).await?;
        self.apply(payment.id, Update::from_inquiry(inquiry)).await
    }

    /// Apply a status report to a stored payment, under a row lock.
    pub(crate) async fn apply(&self, id: i64, update: Update) -> Result<Applied> {
        let (applied, pending) =
            store::transaction(async || apply_locked(id, update).await).await?;
        pending.dispatch().await;
        Ok(applied)
    }

    /// Refund part or all of a paid payment.
    ///
    /// The refund is reserved first (so concurrent refunds can never exceed what was paid), then
    /// sent. The request's `refund_reference` is its idempotency key: a repeat returns the first
    /// refund, and a different amount is [`Error::IdempotencyConflict`]. A refund the provider
    /// accepts but hasn't finished stays `pending` until [`complete_refund`](Self::complete_refund).
    ///
    /// # Errors
    ///
    /// [`Error::RefundExceedsPaid`], [`Error::InvalidState`] (not paid), [`Error::Unsupported`],
    /// provider and database errors.
    pub async fn refund(&self, reference: &str, request: RefundRequest) -> Result<PaymentRefund> {
        let payment = self.find_or_fail(reference).await?;
        if request.amount.minor <= 0 {
            return Err(Error::InvalidRequest(
                "a refund amount must be positive".into(),
            ));
        }
        if request.amount.currency != payment.amount.currency {
            return Err(Error::InvalidRequest(format!(
                "a {} payment cannot be refunded in {}",
                payment.amount.currency.code(),
                request.amount.currency.code()
            )));
        }
        if let Some(existing) =
            store::find_refund(&payment.tenant_key, &request.refund_reference).await?
        {
            if existing.payment_transaction_id != payment.id
                || existing.amount_minor != request.amount.minor
            {
                return Err(Error::IdempotencyConflict(request.refund_reference.clone()));
            }
            return Ok(existing);
        }

        let driver = self.driver(&payment.provider).await?;
        let capabilities = driver.capabilities();
        if !capabilities.supports(Operation::Refund) {
            return Err(Error::unsupported(
                &driver.config().driver,
                Operation::Refund,
            ));
        }

        let refund_reference = request.refund_reference.clone();
        let partial_allowed = capabilities.partial_refunds;
        let reserved = store::transaction(async || {
            let current = store::lock(payment.id).await?;
            if !matches!(
                current.status,
                PaymentStatus::Paid | PaymentStatus::PartiallyRefunded
            ) {
                return Err(Error::InvalidState {
                    reference: current.reference.clone(),
                    status: current.status.to_string(),
                    operation: "refunded".into(),
                });
            }
            let in_flight: i64 = store::refunds(current.id)
                .await?
                .iter()
                .filter(|refund| refund.status == "pending")
                .map(|refund| refund.amount_minor)
                .sum();
            let refundable = current.amount.minor - current.refunded.minor - in_flight;
            if request.amount.minor > refundable {
                return Err(Error::RefundExceedsPaid {
                    requested: request.amount.to_decimal_string(),
                    refundable: Money::new(refundable.max(0), current.amount.currency.clone())
                        .to_decimal_string(),
                });
            }
            if !partial_allowed && request.amount.minor != refundable {
                return Err(Error::InvalidRequest(format!(
                    "`{}` only refunds the full remaining amount",
                    current.provider
                )));
            }
            store::insert_refund(
                &current,
                &refund_reference,
                Some(&refund_reference),
                &request.amount,
                request.reason.as_deref(),
            )
            .await?
            .ok_or_else(|| Error::IdempotencyConflict(refund_reference.clone()))
        })
        .await?;

        match driver.refund(&payment.payment_ref(), &request).await {
            Ok(result) => {
                self.finish_refund(
                    reserved,
                    result.status,
                    result.provider_id.clone(),
                    &result.raw,
                )
                .await
            }
            Err(error) => {
                // A timeout or an unreadable answer may hide a refund the provider made: the
                // reservation stays pending until `complete_refund` settles it, so a retry can't
                // refund twice. A clear refusal releases it.
                let status = if error.is_ambiguous() {
                    "pending"
                } else {
                    "failed"
                };
                store::update_refund(
                    reserved.id,
                    Values::new()
                        .set("status", status.to_owned())
                        .set("last_error", error.to_string()),
                )
                .await?;
                Err(error)
            }
        }
    }

    /// Record the outcome of a pending refund (for providers that finish refunds later).
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`] and database errors.
    pub async fn complete_refund(
        &self,
        refund_reference: &str,
        status: OperationStatus,
        provider_id: Option<String>,
    ) -> Result<PaymentRefund> {
        let refund = store::find_refund(&tenant_key(), refund_reference)
            .await?
            .ok_or_else(|| Error::NotFound(format!("refund `{refund_reference}`")))?;
        self.finish_refund(refund, status, provider_id, &Value::Null)
            .await
    }

    async fn finish_refund(
        &self,
        refund: PaymentRefund,
        status: OperationStatus,
        provider_id: Option<String>,
        raw: &Value,
    ) -> Result<PaymentRefund> {
        let raw_text = if raw.is_null() {
            None
        } else {
            store::json_text(raw)
        };
        let (refund, pending) = store::transaction(async || {
            let current = store::lock(refund.payment_transaction_id).await?;
            let stored = store::find_refund(&refund.tenant_key, &refund.refund_reference)
                .await?
                .ok_or_else(|| Error::NotFound(format!("refund `{}`", refund.refund_reference)))?;
            let mut pending = Pending::default();
            if stored.status != "pending" {
                return Ok((stored, pending));
            }
            let mut values = Values::new();
            if let Some(id) = provider_id.clone() {
                values = values.set("provider_id", id);
            }
            if let Some(raw) = raw_text.clone() {
                values = values.set("raw", raw);
            }
            match status {
                OperationStatus::Pending => {
                    store::update_refund(stored.id, values).await?;
                }
                OperationStatus::Failed => {
                    store::update_refund(stored.id, values.set("status", "failed".to_owned()))
                        .await?;
                }
                OperationStatus::Succeeded => {
                    store::update_refund(stored.id, values.set("status", "succeeded".to_owned()))
                        .await?;
                    // The refunded total is the larger of what the provider last reported
                    // (which may already include this refund, or refunds made elsewhere) and
                    // the refunds egypay recorded as succeeded; never their sum, so a refund an
                    // inquiry already counted isn't counted twice.
                    let recorded: i64 = store::refunds(current.id)
                        .await?
                        .iter()
                        .filter(|refund| refund.status == "succeeded")
                        .map(|refund| refund.amount_minor)
                        .sum();
                    let refunded = current
                        .refunded
                        .minor
                        .max(recorded)
                        .min(current.amount.minor);
                    let next = refund_status(refunded, current.amount.minor);
                    let mut update = Values::new()
                        .set("refunded_minor", refunded)
                        .set("refunded_at", store::now());
                    if current.status.can_transition_to(next) {
                        update = update.set("status", next.as_str().to_owned());
                    }
                    store::update(current.id, update).await?;
                    let to = if current.status.can_transition_to(next) {
                        next
                    } else {
                        current.status
                    };
                    let note = format!(
                        "refund {} of {}",
                        stored.refund_reference,
                        stored.amount()?.to_decimal_string()
                    );
                    store::record_event(
                        current.id,
                        Some(current.status),
                        to,
                        Source::Refund,
                        None,
                        Some(&note),
                        raw,
                    )
                    .await?;
                    let payment = store::find_id(current.id)
                        .await?
                        .ok_or_else(|| Error::NotFound(format!("payment #{}", current.id)))?;
                    let after =
                        store::find_refund(&stored.tenant_key, &stored.refund_reference).await?;
                    pending.status_changed(
                        &payment,
                        current.status,
                        Source::Refund,
                        Some(stored.amount()?),
                        after,
                    );
                }
            }
            let stored = store::find_refund(&refund.tenant_key, &refund.refund_reference)
                .await?
                .ok_or_else(|| Error::NotFound(format!("refund `{}`", refund.refund_reference)))?;
            Ok((stored, pending))
        })
        .await?;
        pending.dispatch().await;
        if refund.status == "failed" {
            let driver = store::find_id(refund.payment_transaction_id)
                .await?
                .map(|payment| payment.provider)
                .unwrap_or_default();
            return Err(Error::Provider {
                driver,
                status: None,
                code: None,
                message: format!("refund `{}` failed", refund.refund_reference),
            });
        }
        Ok(refund)
    }

    async fn operate(
        &self,
        reference: &str,
        operation: Operation,
        allowed: &[PaymentStatus],
        target: PaymentStatus,
        source: Source,
        call: impl AsyncFnOnce(Driver, PaymentTransaction) -> Result<OperationResult>,
    ) -> Result<PaymentTransaction> {
        let payment = self.find_or_fail(reference).await?;
        if !allowed.contains(&payment.status) {
            return Err(Error::InvalidState {
                reference: payment.reference.clone(),
                status: payment.status.to_string(),
                operation: match operation {
                    Operation::Void => "voided",
                    Operation::Capture => "captured",
                    _ => "cancelled",
                }
                .into(),
            });
        }
        let driver = self.driver(&payment.provider).await?;
        let driver_name = driver.config().driver.clone();
        let result = call(driver, payment.clone()).await?;
        match result.status {
            OperationStatus::Succeeded => {
                let mut update = Update::status(target, source);
                update.payload = result.raw;
                Ok(self.apply(payment.id, update).await?.payment)
            }
            OperationStatus::Pending => Ok(payment),
            _ => Err(Error::Provider {
                driver: driver_name,
                status: None,
                code: None,
                message: format!("the provider did not accept the {operation:?} request")
                    .to_lowercase(),
            }),
        }
    }

    /// Void an authorised (or same-day paid) payment.
    ///
    /// # Errors
    ///
    /// [`Error::InvalidState`], [`Error::Unsupported`], provider and database errors.
    pub async fn void(&self, reference: &str) -> Result<PaymentTransaction> {
        self.operate(
            reference,
            Operation::Void,
            &[PaymentStatus::Authorized, PaymentStatus::Paid],
            PaymentStatus::Voided,
            Source::Void,
            async |driver, payment| driver.void(&payment.payment_ref()).await,
        )
        .await
    }

    /// Capture an authorised payment (`None`: the full amount).
    ///
    /// # Errors
    ///
    /// [`Error::InvalidState`], [`Error::Unsupported`], provider and database errors.
    pub async fn capture(
        &self,
        reference: &str,
        amount: Option<Money>,
    ) -> Result<PaymentTransaction> {
        self.operate(
            reference,
            Operation::Capture,
            &[PaymentStatus::Authorized],
            PaymentStatus::Paid,
            Source::Capture,
            async |driver, payment| {
                let amount = amount.unwrap_or_else(|| payment.amount.clone());
                driver.capture(&payment.payment_ref(), &amount).await
            },
        )
        .await
    }

    /// Cancel an unpaid payment (an unpaid reference code or order).
    ///
    /// # Errors
    ///
    /// [`Error::InvalidState`], [`Error::Unsupported`], provider and database errors.
    pub async fn cancel(&self, reference: &str) -> Result<PaymentTransaction> {
        self.operate(
            reference,
            Operation::Cancel,
            &[PaymentStatus::Pending, PaymentStatus::RequiresAction],
            PaymentStatus::Cancelled,
            Source::Cancel,
            async |driver, payment| driver.cancel(&payment.payment_ref()).await,
        )
        .await
    }

    /// Set a status by hand (an offline settlement, a support decision), following the status
    /// machine. The note goes into the history.
    ///
    /// # Errors
    ///
    /// [`Error::InvalidState`] when the transition isn't allowed, [`Error::NotFound`], database
    /// errors.
    pub async fn mark(
        &self,
        reference: &str,
        status: PaymentStatus,
        note: &str,
    ) -> Result<PaymentTransaction> {
        let payment = self.find_or_fail(reference).await?;
        if !payment.status.can_transition_to(status) {
            return Err(Error::InvalidState {
                reference: payment.reference.clone(),
                status: payment.status.to_string(),
                operation: format!("marked {status}"),
            });
        }
        let mut update = Update::status(status, Source::Manual);
        update.note = Some(note.to_owned());
        Ok(self.apply(payment.id, update).await?.payment)
    }

    /// Inquire open payments of the current scope not checked for `older_than` (at most
    /// `limit`, least recently checked first), applying the results. Payments older than
    /// `reconcile_max_age_days` are left alone.
    ///
    /// # Errors
    ///
    /// Database errors (a failed inquiry is reported, not returned).
    pub async fn reconcile(
        &self,
        older_than: SignedDuration,
        limit: u64,
    ) -> Result<ReconcileReport> {
        let now = store::now();
        let before: Timestamp = now - older_than;
        // Capped at 100 years so the subtraction stays in range.
        let max_age = i64::try_from(self.egypay().config().reconcile_max_age_days.min(36_500))
            .unwrap_or(36_500)
            * 86_400;
        let not_before: Timestamp = now - SignedDuration::from_secs(max_age);
        let tenant = tenant_key();
        let open = store::stale_open(before, not_before, limit, Some(&tenant)).await?;
        let mut report = ReconcileReport::default();
        for payment in open {
            report.checked += 1;
            match self.sync_payment(&payment).await {
                Ok(applied) => {
                    if applied.changed {
                        report.changed += 1;
                    } else {
                        store::touch(payment.id).await?;
                    }
                }
                Err(error) => {
                    store::touch(payment.id).await?;
                    report
                        .failed
                        .push((payment.reference.clone(), error.to_string()));
                }
            }
        }
        Ok(report)
    }
}

async fn apply_locked(id: i64, update: Update) -> Result<(Applied, Pending)> {
    let mut pending = Pending::default();
    let current = store::lock(id).await?;

    // Settling needs the provider's amount and currency to match the stored ones. A webhook or
    // inquiry that reports a payment without an amount settles nothing either.
    let settles = matches!(
        update.status,
        PaymentStatus::Paid | PaymentStatus::Authorized
    ) && current.status.can_transition_to(update.status);
    let checked = matches!(update.source, Source::Webhook | Source::Inquiry);
    let problem = match &update.amount {
        Some(amount)
            if settles
                && (amount.currency != current.amount.currency
                    || amount.minor != current.amount.minor) =>
        {
            Some(format!(
                "amount mismatch: expected {} {}, provider reported {} {} as {}",
                current.amount.to_decimal_string(),
                current.amount.currency.code(),
                amount.to_decimal_string(),
                amount.currency.code(),
                update.status
            ))
        }
        None if settles && checked => Some(format!(
            "amount missing: the provider reported {} without an amount",
            update.status
        )),
        _ => None,
    };
    if let Some(note) = problem {
        tracing::warn!(reference = %current.reference, provider = %current.provider, "{note}");
        store::update(id, Values::new().set("last_error", note.clone())).await?;
        store::record_event(
            id,
            Some(current.status),
            current.status,
            update.source,
            update.raw_status.as_deref(),
            Some(&note),
            &update.payload,
        )
        .await?;
        let payment = store::find_id(id)
            .await?
            .ok_or_else(|| Error::NotFound(format!("payment #{id}")))?;
        pending.push(Queued::Mismatch(AmountMismatch {
            payment: payment.clone(),
            expected: current.amount.clone(),
            received: update.amount.clone(),
            reported_status: update.status,
            source: update.source,
        }));
        return Ok((
            Applied {
                payment,
                changed: false,
                mismatch: true,
            },
            pending,
        ));
    }

    let mut values = Values::new();
    let mut touched = false;
    if current.provider_reference.is_none()
        && let Some(reference) = update.provider_reference.clone().filter(|r| !r.is_empty())
    {
        values = values.set("provider_reference", reference);
        touched = true;
    }
    if let Some(transaction_id) = update.transaction_id.clone().filter(|t| !t.is_empty())
        && current.transaction_id.as_deref() != Some(transaction_id.as_str())
        && (current.transaction_id.is_none()
            || (matches!(
                update.status,
                PaymentStatus::Paid | PaymentStatus::Authorized
            ) && !current.status.is_paid()))
    {
        values = values.set("transaction_id", transaction_id);
        touched = true;
    }

    // Refund totals reported by the provider (refunds made outside egypay, or inquiries).
    let mut target = update.status;
    let mut refunded = current.refunded.minor;
    if let Some(reported) = &update.refunded
        && reported.currency == current.amount.currency
        && reported.minor > current.refunded.minor
    {
        refunded = reported.minor.min(current.amount.minor);
    } else if update.status == PaymentStatus::Refunded {
        if current.refunded.minor == 0 {
            // Refunded outside egypay with no total reported: the provider says all of it.
            refunded = current.amount.minor;
        } else {
            // Some providers flag any refund as "refunded". With refunds egypay already
            // recorded and no total reported, the stored total stands.
            target = refund_status(current.refunded.minor, current.amount.minor);
        }
    }
    let refund_delta = refunded - current.refunded.minor;
    if refund_delta > 0 && (current.status.is_paid() || update.status.is_paid()) {
        target = refund_status(refunded, current.amount.minor);
        values = values
            .set("refunded_minor", refunded)
            .set("refunded_at", store::now());
        touched = true;
    }

    let transition = current.status.can_transition_to(target);
    if transition {
        values = values.set("status", target.as_str().to_owned());
        if let Some(column) = timestamp_column(target)
            && column != "refunded_at"
        {
            values = values.set(column, store::now());
        }
        if let Some(method) = &update.method {
            values = values.set("method", store::json_text(method));
        }
        touched = true;
    }
    if (transition || touched)
        && let Some(raw) = update.raw_status.clone()
    {
        values = values.set("raw_status", raw);
    }
    if touched {
        store::update(id, values).await?;
    }
    let refund_progress = refund_delta > 0 && (current.status.is_paid() || update.status.is_paid());
    if transition || refund_progress {
        let to = if transition { target } else { current.status };
        store::record_event(
            id,
            Some(current.status),
            to,
            update.source,
            update.raw_status.as_deref(),
            update.note.as_deref(),
            &update.payload,
        )
        .await?;
    }
    let payment = store::find_id(id)
        .await?
        .ok_or_else(|| Error::NotFound(format!("payment #{id}")))?;
    if transition || refund_progress {
        let amount =
            (refund_delta > 0).then(|| Money::new(refund_delta, current.amount.currency.clone()));
        pending.status_changed(&payment, current.status, update.source, amount, None);
    }
    Ok((
        Applied {
            payment,
            changed: transition,
            mismatch: false,
        },
        pending,
    ))
}
