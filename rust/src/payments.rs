//! Stored payments: checkout with idempotency, settlement with amount checks, refunds, voids,
//! captures, cancellations, inquiries and reconciliation, for one [`Scope`].
//!
//! Every status change runs in a database transaction under a row lock with a conditional update
//! (`… WHERE status = <the status read>`), follows the forward-only status machine
//! ([`PaymentStatus::can_transition_to`]), appends a history row and writes the events to the
//! outbox in the same transaction. After the commit the outbox rows are delivered in the owner's
//! scope; a delivery that fails stays in the outbox for [`Payments::deliver_outbox`].
//!
//! Provider calls never run inside a database transaction: drivers refuse them there.

use std::future::Future;

use laravel::db::{Values, col};
use laravel::time::{SignedDuration, Timestamp};
use serde_json::Value;
use sha2::{Digest as _, Sha256};

use crate::checkout::{Checkout, CheckoutRequest};
use crate::config::{AmountPolicy, Storage};
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    CardToken, Inquiry, OperationResult, OperationStatus, RefundRequest, WebhookEvent, WebhookKind,
};
use crate::manager::{Driver, Egypay};
use crate::method::PaymentMethod;
use crate::money::Money;
use crate::outbox::Outbox;
use crate::routing::SkippedGateway;
use crate::scope::{Owner, Scope};
use crate::status::PaymentStatus;
use crate::store::{
    self, NewTransaction, PaymentIntent, PaymentRefund, PaymentTransaction, Source,
    TransactionEvent,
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
    /// The payment intent, for routed and two-step checkouts.
    pub intent: Option<PaymentIntent>,
    /// Gateways routing skipped before this one (unavailable, refused, unreachable).
    pub skipped: Vec<SkippedGateway>,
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
    pub policy: AmountPolicy,
    pub card: Option<CardToken>,
    pub payer_country: Option<String>,
    pub settled: Option<Money>,
    pub customer_paid: Option<Money>,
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
            policy: AmountPolicy::Exact,
            card: None,
            payer_country: None,
            settled: None,
            customer_paid: None,
        }
    }

    pub(crate) fn policy(mut self, policy: AmountPolicy) -> Self {
        self.policy = policy;
        self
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
            policy: AmountPolicy::Exact,
            card: inquiry.card,
            payer_country: inquiry.payer_country,
            settled: inquiry.settled,
            customer_paid: inquiry.customer_paid,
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
            policy: AmountPolicy::Exact,
            card: if payment_event {
                event.card.clone()
            } else {
                None
            },
            payer_country: event.payer_country.clone(),
            settled: None,
            customer_paid: None,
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

pub(crate) fn fingerprint(provider: &str, request: &CheckoutRequest) -> String {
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

/// Stored payments over the [`Egypay`] drivers, for one [`Scope`].
///
/// [`Payments::current`] works in the current scope (the current tenant, else central);
/// [`scope`](Self::scope) picks another owner explicitly:
///
/// ```no_run
/// # async fn run() -> egypay::Result<()> {
/// use egypay::{CheckoutRequest, Money, Scope, payments::Payments};
///
/// let payments = Payments::current().await?;
/// let started = payments
///     .checkout("paymob", CheckoutRequest::new(Money::egp(150_00)).idempotency_key("order-42"))
///     .await?;
/// let json = started.to_frontend(); // {"link": "https://…", "reference": "pay_…", …}
///
/// // The same, for tenant 7 from a central job:
/// let tenant = payments.scope(Scope::tenant(7));
/// # let _ = (json, tenant);
/// # Ok(()) }
/// ```
#[derive(Clone)]
pub struct Payments {
    egypay: Egypay,
    scope: Scope,
}

impl std::fmt::Debug for Payments {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Payments")
            .field("scope", &self.scope)
            .finish_non_exhaustive()
    }
}

impl Payments {
    /// Payments over `egypay`, in the current scope.
    #[must_use]
    pub const fn new(egypay: Egypay) -> Self {
        Self {
            egypay,
            scope: Scope::Current,
        }
    }

    /// Payments over the application's [`Egypay`] (registered by the service provider), in the
    /// current scope.
    ///
    /// # Errors
    ///
    /// When the manager isn't registered.
    pub async fn current() -> Result<Self> {
        Ok(Self::new(Egypay::clone(
            &*laravel::resolve::<Egypay>().await?,
        )))
    }

    /// The same payments for another scope.
    #[must_use]
    pub fn scope(&self, scope: Scope) -> Self {
        Self {
            egypay: self.egypay.clone(),
            scope,
        }
    }

    /// The scope.
    #[must_use]
    pub const fn current_scope(&self) -> &Scope {
        &self.scope
    }

    /// The owner the scope stands for now.
    #[must_use]
    pub fn owner(&self) -> Owner {
        self.scope.owner()
    }

    /// The manager.
    #[must_use]
    pub const fn egypay(&self) -> &Egypay {
        &self.egypay
    }

    /// The scope whose connection holds `owner`'s payment rows (see
    /// [`Storage`](crate::config::Storage)).
    #[must_use]
    pub fn storage_scope(&self, owner: &Owner) -> Scope {
        match self.egypay.config().storage {
            Storage::Central => Scope::Central,
            Storage::Scoped => Scope::from(owner.clone()),
        }
    }

    /// Run database work for `owner` on its storage connection.
    pub(crate) async fn in_storage<T, F>(&self, owner: &Owner, future: F) -> Result<T>
    where
        F: Future<Output = Result<T>>,
    {
        // Boxed: these futures nest deeply, and unboxed they overflow small (test) stacks.
        Box::pin(self.storage_scope(owner).run(Box::pin(future))).await?
    }

    fn url(&self, kind: &str, provider: &str, owner: &Owner) -> String {
        let config = self.egypay.config();
        let mut url = format!(
            "{}/{}/{kind}/{provider}",
            config.app_url.trim_end_matches('/'),
            config.prefix
        );
        if let Some(tenant) = owner.tenant_id() {
            url.push('/');
            url.push_str(tenant);
        }
        url
    }

    /// The webhook URL for `provider` in this scope (with the tenant segment for a tenant).
    #[must_use]
    pub fn webhook_url(&self, provider: &str) -> String {
        self.url("webhooks", provider, &self.owner())
    }

    /// The return URL for `provider` in this scope.
    #[must_use]
    pub fn return_url(&self, provider: &str) -> String {
        self.url("return", provider, &self.owner())
    }

    /// The driver for config `name` with `owner`'s credentials and `owner`'s availability
    /// settings (see [`EgypaySettings`](crate::settings::EgypaySettings)).
    ///
    /// # Errors
    ///
    /// [`Error::UnknownDriver`], credential and settings errors.
    pub async fn driver_for(&self, owner: &Owner, name: &str) -> Result<Driver> {
        let mut driver = self.egypay.driver_for(owner, name).await?;
        if let Some(settings) = self.settings(owner).await? {
            settings.apply(driver.config_mut());
        }
        Ok(driver)
    }

    /// The owner's egypay settings, when the application registered settings providers.
    pub(crate) async fn settings(
        &self,
        owner: &Owner,
    ) -> Result<Option<crate::settings::EgypaySettings>> {
        let providers = match laravel::resolve::<crate::overrides::SettingsProviders>().await {
            Ok(providers) => crate::overrides::SettingsProviders::clone(&providers),
            Err(_) => crate::overrides::SettingsProviders::defaults(),
        };
        if providers.is_empty() {
            return Ok(None);
        }
        crate::settings::EgypaySettings::resolve_with(
            &Scope::from(owner.clone()),
            self.egypay.config(),
            &providers,
        )
        .await
        .map(Some)
    }

    /// Start a payment with `provider` and store it.
    ///
    /// The webhook and return URLs default to egypay's routes. With an idempotency key, a repeat
    /// returns the stored checkout without calling the provider (`replayed`), and a key reused for
    /// a different provider, amount, currency or method is [`Error::IdempotencyConflict`]. A
    /// failed attempt can be retried with the same key. An attempt whose outcome is unknown (a
    /// timeout) stays `pending` and is never retried by the same key: reconciliation asks the
    /// provider.
    ///
    /// The gateway must be available (enabled, configured, circuit closed, method, currency and
    /// amount within its limits); see [`routing`](crate::routing).
    ///
    /// # Errors
    ///
    /// Validation, availability, driver, provider and database errors.
    pub async fn checkout(
        &self,
        provider: &str,
        request: CheckoutRequest,
    ) -> Result<StartedPayment> {
        let owner = self.owner();
        Box::pin(self.start(&owner, provider, request, None, None, None)).await
    }

    /// Start a payment and store it; the core of every checkout.
    pub(crate) async fn start(
        &self,
        owner: &Owner,
        provider: &str,
        mut request: CheckoutRequest,
        intent: Option<&PaymentIntent>,
        saved_card: Option<&CardToken>,
        routed: Option<&store::RoutedColumns>,
    ) -> Result<StartedPayment> {
        request.validate()?;
        let beneficiary = match (&request.on_behalf_of, owner) {
            (None, _) => String::new(),
            (Some(tenant), Owner::Central) if !tenant.is_empty() => {
                crate::scope::ensure_tenant(tenant).await?;
                tenant.clone()
            }
            (Some(_), _) => {
                return Err(Error::InvalidRequest(
                    "only the central application collects on behalf of a tenant".into(),
                ));
            }
        };
        let driver = self.driver_for(owner, provider).await?;
        let kinds: Vec<&str> = request.methods.iter().map(PaymentMethod::kind).collect();
        // A rules-routed attempt was checked against per-currency limits by the decision; the
        // 0.2 `min_minor`/`max_minor` options apply to the intent's own currency there.
        crate::routing::availability_with(&driver, &request.amount, &kinds, routed.is_none())?;
        if !driver.circuit_closed() {
            return Err(Error::CircuitOpen {
                driver: provider.to_owned(),
            });
        }
        let tenant = owner.key().to_owned();
        let fingerprint = fingerprint(provider, &request);

        if intent.is_none()
            && let Some(key) = request.idempotency_key.clone()
        {
            let existing = self
                .in_storage(owner, store::find_by_idempotency_key(&tenant, &key))
                .await?;
            if let Some(existing) = existing {
                match self.replay(existing, &fingerprint, &key)? {
                    Some(started) => return Ok(started),
                    None => {
                        self.in_storage(owner, store::delete_by_idempotency_key(&tenant, &key))
                            .await?;
                    }
                }
            }
        }

        if request.webhook_url.is_none() {
            request.webhook_url = Some(self.url("webhooks", provider, owner));
        }
        if request.return_url.is_none() {
            request.return_url = Some(self.url("return", provider, owner));
        }

        // A provider that keeps customers (Stripe) reuses the one it made for this customer.
        if let Some(customer_id) = request.customer.id.clone().filter(|id| !id.is_empty())
            && !request.options.contains_key("provider_customer")
        {
            let tenant_id = tenant.clone();
            let gateway = provider.to_owned();
            let known = self
                .in_storage(owner, async move {
                    crate::cards::provider_customer(&tenant_id, &gateway, &customer_id).await
                })
                .await?;
            if let Some(known) = known {
                request
                    .options
                    .insert("provider_customer".into(), Value::String(known));
            }
        }
        let customer = serde_json::to_value(&request.customer).unwrap_or(Value::Null);
        let mut metadata = request.metadata.clone();
        if request
            .options
            .get("save_card")
            .is_some_and(|value| value.as_bool() == Some(true) || value.as_str() == Some("true"))
        {
            metadata.insert("egypay_save_card".into(), Value::Bool(true));
        }
        let new = NewTransaction {
            tenant_id: &tenant,
            provider,
            driver: &driver.config().driver,
            reference: &request.reference,
            idempotency_key: request.idempotency_key.as_deref(),
            fingerprint: &fingerprint,
            amount: &request.amount,
            method: request.primary_method(),
            description: request.description.as_deref(),
            customer: &customer,
            metadata: &metadata,
            intent_id: intent.map(|intent| intent.id),
            beneficiary_id: &beneficiary,
            routed,
        };
        let reserved = self
            .in_storage(owner, store::insert_transaction(new))
            .await?;
        let Some(id) = reserved else {
            // Lost a race on the idempotency key, or the reference is taken.
            if let Some(key) = request.idempotency_key.as_deref() {
                let existing = self
                    .in_storage(owner, store::find_by_idempotency_key(&tenant, key))
                    .await?;
                if let Some(existing) = existing
                    && let Some(started) = self.replay(existing, &fingerprint, key)?
                {
                    return Ok(started);
                }
            }
            return Err(Error::InvalidRequest(format!(
                "payment reference `{}` is already used",
                request.reference
            )));
        };

        let called = match saved_card {
            Some(card) => driver.charge_saved(&request, card).await,
            None => driver.checkout(&request).await,
        };
        let checkout = match called {
            Ok(checkout) => checkout,
            Err(error) => {
                self.record_failed_start(owner, id, &error).await?;
                return Err(error);
            }
        };

        let settled = matches!(
            checkout.status,
            PaymentStatus::Paid | PaymentStatus::Authorized
        );
        let created = checkout.status;
        let action = store::json_text(&checkout.action);
        let raw_request = store::json_text(&checkout.raw_request);
        let raw_response = store::json_text(&checkout.raw_response);
        let provider_reference = checkout.provider_reference.clone();
        let outbox = self
            .in_storage(
                owner,
                store::transaction(async || {
                    store::update(
                        id,
                        Values::new()
                            .set("provider_reference", provider_reference.clone())
                            .set("action", action.clone())
                            .set("raw_request", raw_request.clone())
                            .set("raw_response", raw_response.clone()),
                    )
                    .await?;
                    // A webhook may already have moved the payment on: only a payment still
                    // pending takes the creation status.
                    if created == PaymentStatus::RequiresAction {
                        store::update_if_status(
                            id,
                            PaymentStatus::Pending,
                            Values::new().set("status", created.as_str().to_owned()),
                        )
                        .await?;
                    }
                    let history = store::record_event(
                        id,
                        None,
                        if settled {
                            PaymentStatus::Pending
                        } else {
                            created
                        },
                        Source::Checkout,
                        None,
                        None,
                        &Value::Null,
                    )
                    .await?;
                    let mut outbox = Outbox::default();
                    if let Some(payment) = store::find_id(id).await? {
                        outbox.mirror(&payment, history).await?;
                    }
                    Ok(outbox)
                }),
            )
            .await?;
        Box::pin(self.deliver(owner, outbox)).await;
        let payment = if settled {
            // A charge that settled on creation (a saved card): through the same checks and
            // events as a webhook.
            let mut update =
                Update::status(created, Source::Checkout).policy(driver.config().amount_policy());
            update.amount = Some(checkout.amount.clone());
            update
                .provider_reference
                .clone_from(&checkout.provider_reference);
            self.apply(owner, id, update).await?.payment
        } else {
            self.in_storage(owner, store::find_id(id))
                .await?
                .ok_or_else(|| Error::NotFound(format!("payment `{}`", request.reference)))?
        };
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
            intent: None,
            skipped: Vec::new(),
        })
    }

    /// After a failed create call: a clear refusal fails the attempt; an unknown outcome leaves it
    /// pending (the provider may hold it) for reconciliation.
    async fn record_failed_start(&self, owner: &Owner, id: i64, error: &Error) -> Result<()> {
        let message = error.to_string();
        let ambiguous = error.is_ambiguous();
        self.in_storage(
            owner,
            store::transaction(async || {
                if ambiguous {
                    store::update(id, Values::new().set("last_error", message.clone())).await?;
                    store::record_event(
                        id,
                        Some(PaymentStatus::Pending),
                        PaymentStatus::Pending,
                        Source::Checkout,
                        None,
                        Some(&format!(
                            "outcome unknown, left for reconciliation: {message}"
                        )),
                        &Value::Null,
                    )
                    .await?;
                } else {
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
                    .await?;
                }
                Ok(())
            }),
        )
        .await
    }

    /// The stored checkout for a repeated idempotency key; `None` when the first attempt failed
    /// before reaching the provider (the caller deletes it and tries again).
    pub(crate) fn replay(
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
                status: if existing.last_error.is_some() {
                    "awaiting the provider's confirmation".into()
                } else {
                    "being created".into()
                },
                operation: "checked out again".into(),
            });
        };
        Ok(Some(started_from(existing, action, true)))
    }

    /// A payment of this scope by reference.
    ///
    /// # Errors
    ///
    /// Database errors.
    pub async fn find(&self, reference: &str) -> Result<Option<PaymentTransaction>> {
        let owner = self.owner();
        self.in_storage(&owner, store::find(owner.key(), reference))
            .await
    }

    /// A payment of this scope by reference, or [`Error::NotFound`].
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
        self.in_storage(&payment.owner(), store::events(payment.id))
            .await
    }

    /// A payment's refunds, oldest first.
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`] and database errors.
    pub async fn refunds(&self, reference: &str) -> Result<Vec<PaymentRefund>> {
        let payment = self.find_or_fail(reference).await?;
        self.in_storage(&payment.owner(), store::refunds(payment.id))
            .await
    }

    /// A payment's outbox rows (delivered and pending events), oldest first.
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`] and database errors.
    pub async fn outbox(&self, reference: &str) -> Result<Vec<store::OutboxEntry>> {
        let payment = self.find_or_fail(reference).await?;
        self.in_storage(&payment.owner(), store::outbox_for(payment.id))
            .await
    }

    /// Ask the provider for the payment's state and apply it (with the amount check).
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`], driver, provider and database errors; [`Error::InvalidState`] for a
    /// mirror (it follows the collecting payment).
    pub async fn sync(&self, reference: &str) -> Result<PaymentTransaction> {
        let payment = self.find_or_fail(reference).await?;
        Ok(Box::pin(self.sync_payment(&payment)).await?.payment)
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
        let id = payment.id;
        self.in_storage(&payment.owner(), async move {
            store::update(id, values).await?;
            store::find_id(id)
                .await?
                .ok_or_else(|| Error::NotFound(format!("payment #{id}")))
        })
        .await
    }

    /// Inquire with the payment's own gateway (with the owner's credentials, even when the
    /// gateway is disabled for new checkouts) and apply the answer.
    pub(crate) async fn sync_payment(&self, payment: &PaymentTransaction) -> Result<Applied> {
        if payment.is_mirror() {
            return Err(Error::InvalidState {
                reference: payment.reference.clone(),
                status: "a mirror".into(),
                operation: "inquired (it follows the collecting payment)".into(),
            });
        }
        let owner = payment.owner();
        let driver = self.driver_for(&owner, &payment.provider).await?;
        let mut inquiry = driver.inquire(&payment.payment_ref()).await?;
        if inquiry.completion.is_some()
            && matches!(
                inquiry.status,
                PaymentStatus::Pending | PaymentStatus::RequiresAction
            )
            && let Some(completed) = Box::pin(self.complete_once(&owner, payment, &driver)).await?
        {
            inquiry = completed;
        }
        let update = Update::from_inquiry(inquiry).policy(driver.config().amount_policy());
        self.apply(&owner, payment.id, update).await
    }

    /// The merchant's completion call (a PayPal capture), at most once: claimed on the attempt
    /// (and refused while another attempt of the same intent holds a claim or has paid it), sent
    /// outside any transaction, the claim released only when the provider certainly did nothing.
    /// `None` when this call didn't complete (another one is, or the intent is paid).
    async fn complete_once(
        &self,
        owner: &Owner,
        payment: &PaymentTransaction,
        driver: &Driver,
    ) -> Result<Option<Inquiry>> {
        const STALE_SECONDS: i64 = 120;
        let id = payment.id;
        let intent_id = payment.intent_id;
        let claimed = self
            .in_storage(
                owner,
                store::transaction(async move || {
                    if let Some(intent_id) = intent_id {
                        // The attempt's row first, then its intent's: the global lock order
                        // (settlement takes them in this order too), so a capture claim and a
                        // settlement of the same attempt wait for each other instead of
                        // deadlocking.
                        store::lock(id).await?;
                        let intent = store::lock_intent(intent_id).await?;
                        if intent.paid_transaction_id.is_some_and(|paid| paid != id) {
                            return Ok(false);
                        }
                        let others = store::attempts(intent_id).await?;
                        if others.iter().any(|other| {
                            other.id != id
                                && other.completion_requested_at.is_some()
                                && !matches!(
                                    other.status,
                                    PaymentStatus::Failed
                                        | PaymentStatus::Expired
                                        | PaymentStatus::Cancelled
                                )
                        }) {
                            return Ok(false);
                        }
                    }
                    store::claim_completion(id, STALE_SECONDS).await
                }),
            )
            .await?;
        if !claimed {
            return Ok(None);
        }
        match driver.complete(&payment.payment_ref()).await {
            Ok(inquiry) => Ok(Some(inquiry)),
            Err(error) => {
                if !error.is_ambiguous() {
                    // The provider certainly did nothing: the next sync may try again.
                    self.in_storage(owner, async move {
                        store::update(
                            id,
                            Values::new().set("completion_requested_at", None::<Timestamp>),
                        )
                        .await
                    })
                    .await?;
                }
                Err(error)
            }
        }
    }

    /// Apply a status report to a stored payment of `owner`, under a row lock, then deliver the
    /// events it wrote to the outbox.
    pub(crate) async fn apply(&self, owner: &Owner, id: i64, update: Update) -> Result<Applied> {
        let (applied, outbox) = self
            .in_storage(
                owner,
                store::transaction(async move || Box::pin(apply_locked(id, update)).await),
            )
            .await?;
        Box::pin(self.deliver(owner, outbox)).await;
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
    /// [`Error::RefundExceedsPaid`], [`Error::InvalidState`] (not paid, or a mirror),
    /// [`Error::Unsupported`], provider and database errors.
    pub async fn refund(&self, reference: &str, request: RefundRequest) -> Result<PaymentRefund> {
        Box::pin(self.refund_inner(reference, request)).await
    }

    /// Refund an amount in the intent's (base) currency from a payment collected in another one:
    /// the presentment amount is the proportional share (exact, half-up), and the last refund
    /// takes exactly what is left so the totals match. A payment in its intent's currency is
    /// refunded as is.
    ///
    /// # Errors
    ///
    /// As [`refund`](Self::refund); [`Error::Fx`] for a base amount in another currency or more
    /// than what is left.
    pub async fn refund_in_base(
        &self,
        reference: &str,
        base_amount: Money,
        mut request: RefundRequest,
    ) -> Result<PaymentRefund> {
        let payment = self.find_or_fail(reference).await?;
        let Some(base_total) = payment.base_amount.clone() else {
            request.amount = base_amount;
            return Box::pin(self.refund_inner(reference, request)).await;
        };
        let owner = payment.owner();
        let id = payment.id;
        let refunds = self
            .in_storage(&owner, async move { store::refunds(id).await })
            .await?;
        let counted = refunds.iter().filter(|refund| {
            refund.status != "failed" && refund.refund_reference != request.refund_reference
        });
        let base_before: i64 = counted
            .clone()
            .map(|refund| refund.base_amount_minor.unwrap_or(0))
            .sum();
        let presentment_before: i64 = counted.map(|refund| refund.amount_minor).sum();
        let share = crate::fx::refund_share(
            &base_total,
            &payment.amount,
            &base_amount,
            &Money::new(base_before, base_total.currency.clone()),
            &Money::new(presentment_before, payment.amount.currency.clone()),
        )?;
        request.amount = share;
        let refund = Box::pin(self.refund_inner(reference, request)).await?;
        let refund_id = refund.id;
        let base_minor = base_amount.minor;
        self.in_storage(&owner, async move {
            store::table(store::REFUNDS)
                .filter(col("id").eq(refund_id) & col("base_amount_minor").is_null())
                .update(Values::new().set("base_amount_minor", base_minor))
                .await?;
            Ok(())
        })
        .await?;
        let mut refund = refund;
        refund.base_amount_minor = Some(base_minor);
        Ok(refund)
    }

    async fn refund_inner(&self, reference: &str, request: RefundRequest) -> Result<PaymentRefund> {
        let payment = self.find_or_fail(reference).await?;
        let owner = payment.owner();
        if payment.is_mirror() {
            return Err(Error::InvalidState {
                reference: payment.reference.clone(),
                status: "a mirror".into(),
                operation: "refunded here (refund the collecting payment)".into(),
            });
        }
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
        let existing = self
            .in_storage(
                &owner,
                store::find_refund(&payment.tenant_id, &request.refund_reference),
            )
            .await?;
        if let Some(existing) = existing {
            if existing.payment_transaction_id != payment.id
                || existing.amount_minor != request.amount.minor
            {
                return Err(Error::IdempotencyConflict(request.refund_reference.clone()));
            }
            return Ok(existing);
        }

        let driver = self.driver_for(&owner, &payment.provider).await?;
        let capabilities = driver.capabilities();
        if !capabilities.supports(Operation::Refund) {
            return Err(Error::unsupported(
                &driver.config().driver,
                Operation::Refund,
            ));
        }

        let refund_reference = request.refund_reference.clone();
        let partial_allowed = capabilities.partial_refunds;
        let reserved = self
            .in_storage(
                &owner,
                store::transaction(async || {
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
                            refundable: Money::new(
                                refundable.max(0),
                                current.amount.currency.clone(),
                            )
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
                }),
            )
            .await?;

        match driver.refund(&payment.payment_ref(), &request).await {
            Ok(result) => {
                self.finish_refund(
                    &owner,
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
                let message = error.to_string();
                let id = reserved.id;
                self.in_storage(
                    &owner,
                    store::update_refund(
                        id,
                        Values::new()
                            .set("status", status.to_owned())
                            .set("last_error", message),
                    ),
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
        let owner = self.owner();
        let refund = self
            .in_storage(&owner, store::find_refund(owner.key(), refund_reference))
            .await?
            .ok_or_else(|| Error::NotFound(format!("refund `{refund_reference}`")))?;
        self.finish_refund(&owner, refund, status, provider_id, &Value::Null)
            .await
    }

    async fn finish_refund(
        &self,
        owner: &Owner,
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
        let (refund, outbox) = self
            .in_storage(
                owner,
                store::transaction(async || {
                    let current = store::lock(refund.payment_transaction_id).await?;
                    let stored = store::find_refund(&refund.tenant_id, &refund.refund_reference)
                        .await?
                        .ok_or_else(|| {
                            Error::NotFound(format!("refund `{}`", refund.refund_reference))
                        })?;
                    let mut outbox = Outbox::default();
                    if stored.status != "pending" {
                        return Ok((stored, outbox));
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
                            store::update_refund(
                                stored.id,
                                values.set("status", "failed".to_owned()),
                            )
                            .await?;
                        }
                        OperationStatus::Succeeded => {
                            store::update_refund(
                                stored.id,
                                values.set("status", "succeeded".to_owned()),
                            )
                            .await?;
                            // The refunded total is the larger of what the provider last
                            // reported (which may already include this refund, or refunds made
                            // elsewhere) and the refunds egypay recorded as succeeded; never
                            // their sum, so a refund an inquiry already counted isn't counted
                            // twice.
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
                            let moves = current.status.can_transition_to(next);
                            let mut update = Values::new()
                                .set("refunded_minor", refunded)
                                .set("refunded_at", store::now());
                            if moves {
                                update = update.set("status", next.as_str().to_owned());
                            }
                            store::update(current.id, update).await?;
                            let to = if moves { next } else { current.status };
                            let note = format!(
                                "refund {} of {}",
                                stored.refund_reference,
                                stored.amount()?.to_decimal_string()
                            );
                            let history = store::record_event(
                                current.id,
                                Some(current.status),
                                to,
                                Source::Refund,
                                None,
                                Some(&note),
                                raw,
                            )
                            .await?;
                            let payment = store::find_id(current.id).await?.ok_or_else(|| {
                                Error::NotFound(format!("payment #{}", current.id))
                            })?;
                            outbox
                                .status_changed(
                                    &payment,
                                    current.status,
                                    Source::Refund,
                                    Some(stored.amount()?),
                                    Some(&stored.refund_reference),
                                    history,
                                )
                                .await?;
                        }
                    }
                    let stored = store::find_refund(&refund.tenant_id, &refund.refund_reference)
                        .await?
                        .ok_or_else(|| {
                            Error::NotFound(format!("refund `{}`", refund.refund_reference))
                        })?;
                    Ok((stored, outbox))
                }),
            )
            .await?;
        self.deliver(owner, outbox).await;
        if refund.status == "failed" {
            let payment_id = refund.payment_transaction_id;
            let driver = self
                .in_storage(owner, store::find_id(payment_id))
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
        let verb = match operation {
            Operation::Void => "voided",
            Operation::Capture => "captured",
            _ => "cancelled",
        };
        if !allowed.contains(&payment.status) || payment.is_mirror() {
            return Err(Error::InvalidState {
                reference: payment.reference.clone(),
                status: if payment.is_mirror() {
                    "a mirror".into()
                } else {
                    payment.status.to_string()
                },
                operation: verb.into(),
            });
        }
        let owner = payment.owner();
        let driver = self.driver_for(&owner, &payment.provider).await?;
        let driver_name = driver.config().driver.clone();
        let result = Box::pin(call(driver, payment.clone())).await?;
        match result.status {
            OperationStatus::Succeeded => {
                let mut update = Update::status(target, source);
                update.payload = result.raw;
                Ok(Box::pin(self.apply(&owner, payment.id, update))
                    .await?
                    .payment)
            }
            OperationStatus::Pending => Ok(payment),
            _ => Err(Error::Provider {
                driver: driver_name,
                status: None,
                code: None,
                message: format!("the provider did not accept the {operation} request"),
            }),
        }
    }

    /// Void an authorised (or same-day paid) payment.
    ///
    /// # Errors
    ///
    /// [`Error::InvalidState`], [`Error::Unsupported`], provider and database errors.
    pub async fn void(&self, reference: &str) -> Result<PaymentTransaction> {
        Box::pin(self.operate(
            reference,
            Operation::Void,
            &[PaymentStatus::Authorized, PaymentStatus::Paid],
            PaymentStatus::Voided,
            Source::Void,
            async |driver, payment| driver.void(&payment.payment_ref()).await,
        ))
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
        Box::pin(self.operate(
            reference,
            Operation::Capture,
            &[PaymentStatus::Authorized],
            PaymentStatus::Paid,
            Source::Capture,
            async |driver, payment| {
                let amount = amount.unwrap_or_else(|| payment.amount.clone());
                driver.capture(&payment.payment_ref(), &amount).await
            },
        ))
        .await
    }

    /// Cancel an unpaid payment (an unpaid reference code or order).
    ///
    /// # Errors
    ///
    /// [`Error::InvalidState`], [`Error::Unsupported`], provider and database errors.
    pub async fn cancel(&self, reference: &str) -> Result<PaymentTransaction> {
        Box::pin(self.operate(
            reference,
            Operation::Cancel,
            &[PaymentStatus::Pending, PaymentStatus::RequiresAction],
            PaymentStatus::Cancelled,
            Source::Cancel,
            async |driver, payment| driver.cancel(&payment.payment_ref()).await,
        ))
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
        if payment.is_mirror() {
            return Err(Error::InvalidState {
                reference: payment.reference.clone(),
                status: "a mirror".into(),
                operation: "marked here (mark the collecting payment)".into(),
            });
        }
        if !payment.status.can_transition_to(status) {
            return Err(Error::InvalidState {
                reference: payment.reference.clone(),
                status: payment.status.to_string(),
                operation: format!("marked {status}"),
            });
        }
        let mut update = Update::status(status, Source::Manual);
        update.note = Some(note.to_owned());
        Ok(self
            .apply(&payment.owner(), payment.id, update)
            .await?
            .payment)
    }

    /// Inquire open payments of this scope not checked for `older_than` (at most `limit`, least
    /// recently checked first), applying the results, with every gateway that can be asked
    /// (disabled ones included). Payments older than `reconcile_max_age_days` are left alone,
    /// and so are mirrors.
    ///
    /// # Errors
    ///
    /// Database errors (a failed inquiry is reported, not returned).
    pub async fn reconcile(
        &self,
        older_than: SignedDuration,
        limit: u64,
    ) -> Result<ReconcileReport> {
        let owner = self.owner();
        let now = store::now();
        let before: Timestamp = now - older_than;
        // Capped at 100 years so the subtraction stays in range.
        let max_age = i64::try_from(self.egypay().config().reconcile_max_age_days.min(36_500))
            .unwrap_or(36_500)
            * 86_400;
        let not_before: Timestamp = now - SignedDuration::from_secs(max_age);
        let open = self
            .in_storage(
                &owner,
                store::stale_open(before, not_before, limit, Some(owner.key())),
            )
            .await?;
        let mut report = ReconcileReport::default();
        for payment in open {
            report.checked += 1;
            let id = payment.id;
            match Box::pin(self.sync_payment(&payment)).await {
                Ok(applied) => {
                    if applied.changed {
                        report.changed += 1;
                    } else {
                        self.in_storage(&owner, store::touch(id)).await?;
                    }
                }
                Err(error) => {
                    self.in_storage(&owner, store::touch(id)).await?;
                    report
                        .failed
                        .push((payment.reference.clone(), error.to_string()));
                }
            }
        }
        // Events whose delivery failed earlier.
        self.deliver_outbox(SignedDuration::from_secs(60), limit)
            .await?;
        Ok(report)
    }
}

pub(crate) fn started_from(
    payment: PaymentTransaction,
    action: crate::checkout::CheckoutAction,
    replayed: bool,
) -> StartedPayment {
    let checkout = Checkout {
        provider: payment.provider.clone(),
        reference: payment.reference.clone(),
        provider_reference: payment.provider_reference.clone(),
        status: payment.status,
        action,
        amount: payment.amount.clone(),
        raw_request: payment.raw_request.clone(),
        raw_response: payment.raw_response.clone(),
    };
    StartedPayment {
        payment,
        checkout,
        replayed,
        intent: None,
        skipped: Vec::new(),
    }
}

/// The amount check: what a provider reports must match what was stored before anything
/// settles. `None` when it does.
fn amount_problem(current: &PaymentTransaction, update: &Update, settles: bool) -> Option<String> {
    if !settles {
        return None;
    }
    let checked = matches!(
        update.source,
        Source::Webhook | Source::Inquiry | Source::Checkout
    );
    match &update.amount {
        Some(amount) => {
            let ok = amount.currency == current.amount.currency
                && match update.policy {
                    AmountPolicy::Exact => amount.minor == current.amount.minor,
                    AmountPolicy::AtLeast => amount.minor >= current.amount.minor,
                };
            (!ok).then(|| {
                format!(
                    "amount mismatch: expected {}{} {}, provider reported {} {} as {}",
                    if update.policy == AmountPolicy::AtLeast {
                        "at least "
                    } else {
                        ""
                    },
                    current.amount.to_decimal_string(),
                    current.amount.currency.code(),
                    amount.to_decimal_string(),
                    amount.currency.code(),
                    update.status
                )
            })
        }
        None if checked => Some(format!(
            "amount missing: the provider reported {} without an amount",
            update.status
        )),
        None => None,
    }
}

/// Apply `update` to payment `id` inside the caller's transaction.
///
/// Lock order: the payment's row, then (when a paid attempt pays its intent) the intent's row.
/// Every transaction that locks both takes them in this order, so two of them never wait on each
/// other in a cycle (see `docs/DESIGN.md`, "Lock order").
async fn apply_locked(id: i64, update: Update) -> Result<(Applied, Outbox)> {
    let mut outbox = Outbox::default();
    let current = store::lock(id).await?;

    // Settling needs the provider's amount and currency to match the stored ones. A webhook or
    // inquiry that reports a payment without an amount settles nothing either.
    let settles = matches!(
        update.status,
        PaymentStatus::Paid | PaymentStatus::Authorized
    ) && current.status.can_transition_to(update.status);
    if let Some(note) = amount_problem(&current, &update, settles) {
        tracing::warn!(reference = %current.reference, provider = %current.provider, "{note}");
        store::update(id, Values::new().set("last_error", note.clone())).await?;
        let history = store::record_event(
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
        outbox.mismatch(&payment, &update, history).await?;
        return Ok((
            Applied {
                payment,
                changed: false,
                mismatch: true,
            },
            outbox,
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
    let mut review: Option<String> = None;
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
        if settles && let Some(amount) = &update.amount {
            values = values.set("paid_minor", amount.minor);
        }
        if target == PaymentStatus::Paid
            && matches!(
                current.status,
                PaymentStatus::Failed | PaymentStatus::Expired | PaymentStatus::Cancelled
            )
        {
            review = Some(format!(
                "paid after it was {}: the customer may have paid twice",
                current.status
            ));
        }
        touched = true;
    }
    if (transition || touched)
        && let Some(raw) = update.raw_status.clone()
    {
        values = values.set("raw_status", raw);
    }
    if touched && !store::update_if_status(id, current.status, values).await? {
        // Another writer changed the status between the read and this write (an engine without
        // row locks): the change it made stands, this report is a no-op.
        let payment = store::find_id(id)
            .await?
            .ok_or_else(|| Error::NotFound(format!("payment #{id}")))?;
        return Ok((
            Applied {
                payment,
                changed: false,
                mismatch: false,
            },
            outbox,
        ));
    }

    // What the provider reports about the payer and the settlement, kept once.
    let mut extra = Values::new();
    let mut extra_touched = false;
    if current.payer_country.is_none()
        && let Some(country) = update
            .payer_country
            .as_deref()
            .and_then(crate::routing::context::normalize_country)
    {
        extra = extra.set("payer_country", country);
        extra_touched = true;
    }
    if current.settled.is_none()
        && let Some(settled) = &update.settled
    {
        extra = extra
            .set("settled_minor", settled.minor)
            .set("settled_currency", settled.currency.code().to_owned());
        extra_touched = true;
    }
    if current.customer_paid.is_none()
        && let Some(paid) = &update.customer_paid
    {
        extra = extra
            .set("customer_paid_minor", paid.minor)
            .set("customer_paid_currency", paid.currency.code().to_owned());
        extra_touched = true;
    }
    if extra_touched {
        store::update(id, extra).await?;
    }
    // A route chosen for the customer's country, paid with a card from another one. Checked on
    // the transition to paid (with the country this report carries, or one an earlier report
    // stored), and when the country first arrives for an already-paid attempt (a webhook settled
    // it and the follow-up inquiry reported the card).
    let reported_country = update
        .payer_country
        .as_deref()
        .and_then(crate::routing::context::normalize_country);
    let paid_from = if transition && target == PaymentStatus::Paid {
        reported_country.or_else(|| current.payer_country.clone())
    } else if !transition && current.status.is_paid() && current.payer_country.is_none() {
        reported_country
    } else {
        None
    };
    if let Some(paid_from) = paid_from
        && let Some(intent_id) = current.intent_id
        && let Some(intent) = store::find_intent_id(intent_id).await?
        && let Some(plan) = intent
            .routing_decision
            .as_ref()
            .and_then(|plan| serde_json::from_value::<crate::routing::Plan>(plan.clone()).ok())
        && plan.country_sensitive
        && let Some(routed) = plan.country.value.as_deref()
        && routed != paid_from
    {
        let mismatch = format!("country_mismatch: routed {routed}, card {paid_from}");
        review = Some(match review {
            Some(first) => format!("{first}; {mismatch}"),
            None => mismatch,
        });
    }
    // The intent of a paid attempt: the first paid attempt pays it; a second is a double payment.
    if transition
        && target == PaymentStatus::Paid
        && let Some(intent_id) = current.intent_id
    {
        let intent = store::lock_intent(intent_id).await?;
        let won = match intent.paid_transaction_id {
            Some(paid) => paid == id,
            None => store::claim_intent_paid(intent_id, id).await?,
        };
        if !won {
            let twice = format!(
                "intent {} was already paid by another attempt: the customer paid twice",
                intent.reference
            );
            review = Some(match review {
                Some(first) => format!("{first}; {twice}"),
                None => twice,
            });
        }
    }
    if let Some(reason) = &review {
        store::flag_review(id, reason).await?;
    }

    let refund_progress = refund_delta > 0 && (current.status.is_paid() || update.status.is_paid());
    let mut history = None;
    if transition || refund_progress {
        let to = if transition { target } else { current.status };
        let note = match (&update.note, &review) {
            (Some(note), Some(reason)) => Some(format!("{note}; {reason}")),
            (note, reason) => note.clone().or_else(|| reason.clone()),
        };
        history = Some(
            store::record_event(
                id,
                Some(current.status),
                to,
                update.source,
                update.raw_status.as_deref(),
                note.as_deref(),
                &update.payload,
            )
            .await?,
        );
    }
    let payment = store::find_id(id)
        .await?
        .ok_or_else(|| Error::NotFound(format!("payment #{id}")))?;
    // A card reported for a paid payment (on the transition, or by a later inquiry that looked
    // it up): kept once per token.
    if target == PaymentStatus::Paid
        && payment.status == PaymentStatus::Paid
        && let Some(card) = &update.card
    {
        crate::cards::remember(&payment, card).await?;
    }
    if let Some(history) = history {
        let amount =
            (refund_delta > 0).then(|| Money::new(refund_delta, current.amount.currency.clone()));
        outbox
            .status_changed(
                &payment,
                current.status,
                update.source,
                amount,
                None,
                history,
            )
            .await?;
        if let Some(reason) = review {
            outbox.review(&payment, &reason, history).await?;
        }
    } else if let Some(reason) = review {
        // Flagged without a status change (the payer's country arrived after the settlement):
        // the history records why, and the review event is announced.
        let note = store::record_event(
            id,
            Some(current.status),
            current.status,
            update.source,
            update.raw_status.as_deref(),
            Some(&reason),
            &update.payload,
        )
        .await?;
        outbox.review(&payment, &reason, note).await?;
    }
    Ok((
        Applied {
            payment,
            changed: transition,
            mismatch: false,
        },
        outbox,
    ))
}
