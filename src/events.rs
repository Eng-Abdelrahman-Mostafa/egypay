//! Events dispatched through the framework's event bus.
//!
//! Payment events are dispatched after the database transaction that changed the payment commits,
//! so a listener always sees the committed row. Listen with
//! `events.listen(async |event: Event<egypay::events::PaymentSucceeded>| { .. })` or a
//! `#[listener]` function. Make fulfilment listeners queued: a failing listener is logged and does
//! not undo (or retry) the payment change.

use crate::gateway::WebhookEvent;
use crate::money::Money;
use crate::status::PaymentStatus;
use crate::store::{PaymentRefund, PaymentTransaction, Source};

/// A payment became `paid`.
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct PaymentSucceeded {
    /// The payment, as committed.
    pub payment: PaymentTransaction,
}

/// A payment was authorised (and needs a capture).
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct PaymentAuthorized {
    /// The payment, as committed.
    pub payment: PaymentTransaction,
}

/// A payment failed.
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct PaymentFailed {
    /// The payment, as committed.
    pub payment: PaymentTransaction,
}

/// A payment (or its reference code) expired unpaid.
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct PaymentExpired {
    /// The payment, as committed.
    pub payment: PaymentTransaction,
}

/// An unpaid payment was cancelled.
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct PaymentCancelled {
    /// The payment, as committed.
    pub payment: PaymentTransaction,
}

/// A payment was voided.
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct PaymentVoided {
    /// The payment, as committed.
    pub payment: PaymentTransaction,
}

/// Money was returned for a payment.
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct PaymentRefunded {
    /// The payment, as committed (its `refunded` is the running total).
    pub payment: PaymentTransaction,
    /// What this refund returned, when known.
    pub amount: Option<Money>,
    /// The refund row, for refunds made through egypay.
    pub refund: Option<PaymentRefund>,
}

/// Any status change. Dispatched alongside the specific event.
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct PaymentStatusChanged {
    /// The payment, as committed.
    pub payment: PaymentTransaction,
    /// The status before.
    pub from: PaymentStatus,
    /// The status after.
    pub to: PaymentStatus,
    /// Where the change came from.
    pub source: Source,
}

/// A provider reported a payment with a different amount or currency than the stored one, or
/// without an amount. Nothing was settled; the report is in the payment's history.
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct AmountMismatch {
    /// The payment, unchanged.
    pub payment: PaymentTransaction,
    /// What was stored.
    pub expected: Money,
    /// What the provider reported (`None`: it reported a payment without an amount).
    pub received: Option<Money>,
    /// The status the provider reported.
    pub reported_status: PaymentStatus,
    /// Where the report came from.
    pub source: Source,
}

/// A webhook passed verification and was stored (before processing).
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct WebhookReceived {
    /// The driver config name.
    pub provider: String,
    /// The tenant the URL named (`""` for central).
    pub tenant_key: String,
    /// The verified event.
    pub event: WebhookEvent,
    /// `true` when this event was received before (a replay or a provider retry).
    pub duplicate: bool,
}

/// A webhook was rejected (unknown driver, missing credentials, missing or bad signature, stale).
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct WebhookRejected {
    /// The driver name from the URL.
    pub provider: String,
    /// The tenant the URL named (`""` for central).
    pub tenant_key: String,
    /// Why, without secrets.
    pub reason: String,
    /// The HTTP status answered.
    pub status: u16,
}

/// Events collected while a database transaction runs, dispatched once it commits.
#[derive(Debug, Default)]
pub(crate) struct Pending(Vec<Queued>);

#[derive(Debug)]
// Short-lived (collected during a transaction, dispatched after it): boxing buys nothing.
#[allow(clippy::large_enum_variant)]
pub(crate) enum Queued {
    Succeeded(PaymentSucceeded),
    Authorized(PaymentAuthorized),
    Failed(PaymentFailed),
    Expired(PaymentExpired),
    Cancelled(PaymentCancelled),
    Voided(PaymentVoided),
    Refunded(PaymentRefunded),
    Changed(PaymentStatusChanged),
    Mismatch(AmountMismatch),
}

impl Pending {
    pub(crate) fn push(&mut self, event: Queued) {
        self.0.push(event);
    }

    /// The events for a status change from `from` to the payment's current status.
    pub(crate) fn status_changed(
        &mut self,
        payment: &PaymentTransaction,
        from: PaymentStatus,
        source: Source,
        refunded: Option<Money>,
        refund: Option<PaymentRefund>,
    ) {
        let to = payment.status;
        let specific = match to {
            PaymentStatus::Paid => Some(Queued::Succeeded(PaymentSucceeded {
                payment: payment.clone(),
            })),
            PaymentStatus::Authorized => Some(Queued::Authorized(PaymentAuthorized {
                payment: payment.clone(),
            })),
            PaymentStatus::Failed => Some(Queued::Failed(PaymentFailed {
                payment: payment.clone(),
            })),
            PaymentStatus::Expired => Some(Queued::Expired(PaymentExpired {
                payment: payment.clone(),
            })),
            PaymentStatus::Cancelled => Some(Queued::Cancelled(PaymentCancelled {
                payment: payment.clone(),
            })),
            PaymentStatus::Voided => Some(Queued::Voided(PaymentVoided {
                payment: payment.clone(),
            })),
            PaymentStatus::Refunded | PaymentStatus::PartiallyRefunded => {
                Some(Queued::Refunded(PaymentRefunded {
                    payment: payment.clone(),
                    amount: refunded,
                    refund,
                }))
            }
            PaymentStatus::Pending | PaymentStatus::RequiresAction => None,
        };
        if let Some(event) = specific {
            self.0.push(event);
        }
        if from == to {
            return;
        }
        self.0.push(Queued::Changed(PaymentStatusChanged {
            payment: payment.clone(),
            from,
            to,
            source,
        }));
    }

    /// Dispatch everything. A failing listener is logged, not returned: the payment change is
    /// already committed.
    pub(crate) async fn dispatch(self) {
        for event in self.0 {
            let result = match event {
                Queued::Succeeded(event) => laravel::event::dispatch(event).await,
                Queued::Authorized(event) => laravel::event::dispatch(event).await,
                Queued::Failed(event) => laravel::event::dispatch(event).await,
                Queued::Expired(event) => laravel::event::dispatch(event).await,
                Queued::Cancelled(event) => laravel::event::dispatch(event).await,
                Queued::Voided(event) => laravel::event::dispatch(event).await,
                Queued::Refunded(event) => laravel::event::dispatch(event).await,
                Queued::Changed(event) => laravel::event::dispatch(event).await,
                Queued::Mismatch(event) => laravel::event::dispatch(event).await,
            };
            if let Err(error) = result {
                tracing::error!(error = %error, "an egypay event listener failed");
            }
        }
    }
}

/// Dispatch one event, logging a listener failure.
pub(crate) async fn dispatch<E: Send + Sync + 'static>(event: E) {
    if let Err(error) = laravel::event::dispatch(event).await {
        tracing::error!(error = %error, "an egypay event listener failed");
    }
}
