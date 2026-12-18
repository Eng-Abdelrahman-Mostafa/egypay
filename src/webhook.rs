//! The webhook pipeline.
//!
//! 1. Resolve the driver and the URL owner's credentials (unknown driver: 404; missing
//!    credentials: 401). A gateway disabled for new checkouts still verifies: payments it
//!    already created must settle.
//! 2. Verify the signature over the raw bytes and normalise the event (missing or bad: 401).
//!    Nothing is looked up or stored for an unverified request, and it is never queued or
//!    replayed; a [`WebhookRejected`] event reports it.
//! 3. Reject a signed timestamp older than the tolerance, when one is configured.
//! 4. Store a receipt under the unique (provider, owner, event key): duplicate deliveries share
//!    it. A repeat of an event already processed is acknowledged without processing it again.
//! 5. Claim the receipt (`UPDATE … WHERE status IN ('received','failed')`): of concurrent
//!    deliveries exactly one processes it; the others answer as duplicates.
//! 6. Process now, or in [`ProcessWebhook`](crate::jobs::ProcessWebhook) when queued: find the
//!    payment by the event's signed identifiers within the owner **and** provider (never a
//!    mirror), confirm with an inquiry when the driver's signature doesn't cover the outcome,
//!    then apply the status with the amount check under a row lock and a conditional update.
//! 7. Answer with the driver's acknowledgement (PaySky's JSON, `{"received":true}` elsewhere).
//!
//! A processing failure answers 500 so the provider retries, and leaves the receipt `failed` for
//! `egypay:webhooks:retry`.
//!
//! [`handle_any`] serves a single callback URL for every gateway: it identifies the provider by
//! which gateway's signature verifies, never by the payload's shape.

use crate::error::Operation;
use crate::error::{Error, Result};
use crate::events::{self, WebhookReceived, WebhookRejected};
use crate::gateway::{IncomingRequest, WebhookEvent, WebhookKind};
use crate::payments::{Payments, Update};
use crate::scope::{Owner, Scope};
use crate::status::PaymentStatus;
use crate::store::{self, WebhookReceipt};

/// A receipt claimed this long ago without finishing is presumed abandoned.
const STALE_CLAIM_SECONDS: i64 = 300;

/// The HTTP answer to a webhook.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct WebhookResponse {
    /// Status code.
    pub status: u16,
    /// Content type.
    pub content_type: &'static str,
    /// Body.
    pub body: String,
    /// What happened.
    pub outcome: WebhookOutcome,
}

/// What the pipeline did with a webhook.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub enum WebhookOutcome {
    /// Applied to the payment with this reference.
    Processed {
        /// The payment's reference.
        reference: String,
    },
    /// Verified, but the amount or currency differs from the stored payment: recorded in the
    /// payment's history and reported with [`AmountMismatch`](crate::events::AmountMismatch),
    /// nothing settled.
    AmountMismatch {
        /// The payment's reference.
        reference: String,
    },
    /// Verified and stored, processing queued.
    Queued,
    /// Verified, but already processed before (a replay or a provider retry).
    Duplicate,
    /// Verified, but no payment of this tenant and provider matches it.
    Ignored(String),
    /// Rejected before verification succeeded.
    Rejected(String),
    /// Verified, but processing failed (the provider should retry).
    Failed(String),
}

fn reject(provider: &str, tenant: &str, error: &Error) -> (WebhookResponse, WebhookRejected) {
    let status = error.webhook_status();
    let reason = match error {
        Error::UnknownDriver(_) => "unknown payment driver".to_owned(),
        Error::NotConfigured { .. } => "payment driver not configured".to_owned(),
        Error::MissingSignature { .. } => "missing signature".to_owned(),
        Error::InvalidSignature { .. } => "invalid signature".to_owned(),
        Error::StaleCallback { .. } => "stale callback".to_owned(),
        other => other.to_string(),
    };
    tracing::warn!(provider, tenant, status, reason = %reason, "egypay webhook rejected");
    (
        WebhookResponse {
            status,
            content_type: "application/json",
            body: serde_json::json!({ "error": reason }).to_string(),
            outcome: WebhookOutcome::Rejected(reason.clone()),
        },
        WebhookRejected {
            provider: provider.to_owned(),
            tenant_id: tenant.to_owned(),
            reason,
            status,
        },
    )
}

async fn dispatch_in(owner: &Owner, event: impl Send + Sync + 'static) {
    if let Err(error) = Scope::from(owner.clone())
        .run(events::dispatch(event))
        .await
    {
        tracing::error!(error = %error, "egypay could not enter the owner's scope for an event");
    }
}

/// Run the pipeline for a webhook to `provider` for `payments`' owner.
pub async fn handle(
    payments: &Payments,
    provider: &str,
    request: &IncomingRequest,
) -> WebhookResponse {
    let owner = payments.owner();
    match Box::pin(verify(payments, &owner, provider, request)).await {
        Ok((ack, event)) => {
            Box::pin(receive(payments, &owner, provider, "route", ack, event)).await
        }
        Err(error) => {
            let (response, event) = reject(provider, owner.key(), &error);
            dispatch_in(&owner, event).await;
            response
        }
    }
}

/// Run the pipeline for a webhook to the single callback URL: every candidate gateway of the
/// owner (`EGYPAY_CALLBACK_GATEWAYS`, else every configured one) tries to verify the raw
/// request; exactly one must succeed. None (or more than one) is rejected with 401, and nothing
/// is read from the payload to guess the provider.
pub async fn handle_any(payments: &Payments, request: &IncomingRequest) -> WebhookResponse {
    let owner = payments.owner();
    let config = payments.egypay().config();
    let candidates: Vec<String> = if config.callback_gateways.is_empty() {
        config.drivers.keys().cloned().collect()
    } else {
        config.callback_gateways.clone()
    };
    let mut verified = Vec::new();
    for name in &candidates {
        // The header pre-filter only skips work; acceptance still needs a verified signature.
        let claims = payments
            .driver_for(&owner, name)
            .await
            .is_ok_and(|driver| driver.claims_webhook(request));
        if !claims {
            continue;
        }
        if let Ok(found) = Box::pin(verify(payments, &owner, name, request)).await {
            verified.push((name.clone(), found));
        }
    }
    let ambiguous = verified.len() > 1;
    match verified.pop() {
        Some((name, (ack, event))) if !ambiguous => {
            Box::pin(receive(payments, &owner, &name, "callback", ack, event)).await
        }
        _ => {
            let error = Error::InvalidSignature {
                driver: if ambiguous {
                    "several gateways (ambiguous)".into()
                } else {
                    "no gateway".into()
                },
            };
            let (response, event) = reject("", owner.key(), &error);
            dispatch_in(&owner, event).await;
            response
        }
    }
}

async fn verify(
    payments: &Payments,
    owner: &Owner,
    provider: &str,
    request: &IncomingRequest,
) -> Result<(crate::gateway::WebhookAck, WebhookEvent)> {
    let driver = payments.driver_for(owner, provider).await?;
    let event = driver.verify_webhook(request).await?;
    let tolerance = driver.webhook_tolerance(payments.egypay().config().webhook.tolerance_seconds);
    if tolerance > 0
        && let Some(signed_at) = event.signed_at
    {
        let now = crate::now().timestamp().as_second();
        if now.abs_diff(signed_at) > tolerance {
            return Err(Error::StaleCallback {
                driver: driver.config().driver.clone(),
            });
        }
    }
    Ok((driver.webhook_ack(), event))
}

async fn receive(
    payments: &Payments,
    owner: &Owner,
    provider: &str,
    format: &str,
    ack: crate::gateway::WebhookAck,
    event: WebhookEvent,
) -> WebhookResponse {
    let respond = |outcome: WebhookOutcome| WebhookResponse {
        status: ack.status,
        content_type: ack.content_type,
        body: ack.body.clone(),
        outcome,
    };
    let failed = |message: String| WebhookResponse {
        status: 500,
        content_type: "application/json",
        body: r#"{"error":"processing failed"}"#.into(),
        outcome: WebhookOutcome::Failed(message),
    };

    let tenant = owner.key().to_owned();
    let stored = payments
        .in_storage(owner, async {
            let fresh = store::insert_receipt(&tenant, provider, &event, format).await?;
            let receipt = store::find_receipt(&tenant, provider, &event.event_key)
                .await?
                .ok_or_else(|| Error::NotFound("webhook receipt".into()))?;
            Ok::<_, Error>((fresh, receipt))
        })
        .await;
    let (fresh, receipt) = match stored {
        Ok(stored) => stored,
        Err(error) => {
            tracing::error!(provider, error = %error, "egypay could not store a webhook receipt");
            return failed(error.to_string());
        }
    };
    dispatch_in(
        owner,
        WebhookReceived {
            provider: provider.to_owned(),
            tenant_id: tenant.clone(),
            event: event.clone(),
            duplicate: !fresh,
        },
    )
    .await;

    if !fresh && matches!(receipt.status.as_str(), "processed" | "ignored") {
        return respond(WebhookOutcome::Duplicate);
    }

    let config = payments.egypay().config();
    if config.webhook.queue {
        // A repeat of an unprocessed event queues again: the job's claim lets one run.
        let queued = crate::jobs::ProcessWebhook {
            receipt_id: receipt.id,
            tenant_id: tenant,
        }
        .dispatch()
        .on_queue(config.webhook.queue_name.clone())
        .await;
        return match queued {
            Ok(_) => respond(WebhookOutcome::Queued),
            Err(error) => failed(error.to_string()),
        };
    }

    match Box::pin(process(payments, &receipt)).await {
        Ok(outcome) => respond(outcome),
        Err(error) => failed(error.to_string()),
    }
}

/// Process a stored receipt: find the payment, confirm by inquiry when needed, apply.
///
/// # Errors
///
/// Driver, provider and database errors. The receipt is marked `failed` with the error.
pub async fn process_receipt(payments: &Payments, receipt_id: i64) -> Result<WebhookOutcome> {
    let owner = payments.owner();
    let receipt = payments
        .in_storage(&owner, store::find_receipt_id(receipt_id))
        .await?
        .ok_or_else(|| Error::NotFound(format!("webhook receipt #{receipt_id}")))?;
    if matches!(receipt.status.as_str(), "processed" | "ignored") {
        return Ok(WebhookOutcome::Duplicate);
    }
    Box::pin(process(payments, &receipt)).await
}

async fn process(payments: &Payments, receipt: &WebhookReceipt) -> Result<WebhookOutcome> {
    let owner = Owner::from_key(&receipt.tenant_id);
    let claimed = payments
        .in_storage(
            &owner,
            store::claim_receipt(receipt.id, STALE_CLAIM_SECONDS),
        )
        .await?;
    if !claimed {
        // Another delivery (or worker) is processing it, or already did.
        return Ok(WebhookOutcome::Duplicate);
    }
    let result = Box::pin(process_inner(payments, &owner, receipt)).await;
    let id = receipt.id;
    let marked = match &result {
        Ok(WebhookOutcome::Processed { reference }) => {
            payments
                .in_storage(
                    &owner,
                    store::mark_receipt(id, "processed", Some(reference), None),
                )
                .await
        }
        Ok(WebhookOutcome::AmountMismatch { reference }) => {
            payments
                .in_storage(
                    &owner,
                    store::mark_receipt(id, "processed", Some(reference), Some("amount mismatch")),
                )
                .await
        }
        Ok(WebhookOutcome::Ignored(reason)) => {
            payments
                .in_storage(
                    &owner,
                    store::mark_receipt(id, "ignored", None, Some(reason)),
                )
                .await
        }
        Ok(_) => Ok(()),
        Err(error) => {
            tracing::error!(
                provider = %receipt.provider,
                receipt = receipt.id,
                error = %error,
                "egypay webhook processing failed"
            );
            let message = error.to_string();
            payments
                .in_storage(
                    &owner,
                    store::mark_receipt(id, "failed", None, Some(&message)),
                )
                .await
        }
    };
    marked?;
    result
}

async fn process_inner(
    payments: &Payments,
    owner: &Owner,
    receipt: &WebhookReceipt,
) -> Result<WebhookOutcome> {
    let event = receipt.event()?;
    let payment = payments
        .in_storage(
            owner,
            store::find_for_provider(
                &receipt.tenant_id,
                &receipt.provider,
                event.reference.as_deref(),
                event.provider_reference.as_deref(),
                event.transaction_id.as_deref(),
            ),
        )
        .await?;
    let Some(payment) = payment else {
        return Ok(WebhookOutcome::Ignored(
            "no payment of this owner and provider matches the webhook".into(),
        ));
    };
    if event.kind == WebhookKind::Dispute {
        return Box::pin(dispute(payments, owner, &payment, &event)).await;
    }
    let driver = payments.driver_for(owner, &receipt.provider).await?;
    let capabilities = driver.capabilities();
    // A refund or void event carries the refund's amount, not the payment's totals: when the
    // provider can be asked, its inquiry settles the totals instead.
    // A paid payment that asked to save the card, on a webhook without a (signed) card: the
    // driver's inquiry is where it finds the card.
    let wants_card = event.kind == WebhookKind::Payment
        && event.card.is_none()
        && event.status == PaymentStatus::Paid
        && payment.payment_ref().save_card_for.is_some()
        && capabilities.supports(Operation::Inquire);
    // An event that asks for the merchant's completion call (a PayPal approval) goes through the
    // inquiry, which completes it once.
    let trust_payload = capabilities.signature_covers_outcome
        && event.completion.is_none()
        && (event.kind == WebhookKind::Payment || !capabilities.supports(Operation::Inquire));
    let applied = if trust_payload {
        let update = Update::from_webhook(&event).policy(driver.config().amount_policy());
        let applied = payments.apply(owner, payment.id, update).await?;
        // A payment routed by rules learns the card's country from the provider's records
        // (Stripe's signed session doesn't carry it): the same best-effort inquiry fills it,
        // and the country check runs then.
        let wants_country = event.kind == WebhookKind::Payment
            && event.payer_country.is_none()
            && applied.payment.routing_rule.is_some()
            && applied.payment.payer_country.is_none()
            && capabilities.supports(Operation::Inquire);
        let wants_card = wants_card
            && !payments
                .in_storage(owner, crate::cards::saved_by(&applied.payment))
                .await?;
        if (wants_card || wants_country)
            && !applied.mismatch
            && applied.payment.status == PaymentStatus::Paid
        {
            // The payment settled from the signed webhook as before; the card lookup is best
            // effort (the next webhook or a sync tries again).
            if let Err(error) = payments.sync_payment(&applied.payment).await {
                tracing::warn!(reference = %applied.payment.reference, error = %error, "egypay saved card and country lookup failed");
            }
        }
        applied
    } else {
        // The signature proves who sent it, not what happened: ask the provider, with the ids
        // the (verified) callback carries.
        let payment = payments
            .remember_ids(
                &payment,
                event.provider_reference.as_deref(),
                event.transaction_id.as_deref(),
            )
            .await?;
        payments.sync_payment(&payment).await?
    };
    if applied.mismatch {
        return Ok(WebhookOutcome::AmountMismatch {
            reference: applied.payment.reference,
        });
    }
    Ok(WebhookOutcome::Processed {
        reference: applied.payment.reference,
    })
}

/// Reprocess failed (or never processed) receipts of `payments`' owner last touched more than
/// `older_than` ago. Returns (retried, succeeded).
///
/// # Errors
///
/// Database errors.
pub async fn retry_failed(
    payments: &Payments,
    older_than: laravel::time::SignedDuration,
    limit: u64,
    max_attempts: i64,
) -> Result<(usize, usize)> {
    let owner = payments.owner();
    let before = store::now() - older_than;
    let receipts = payments
        .in_storage(
            &owner,
            store::retryable_receipts(owner.key(), before, limit, max_attempts),
        )
        .await?;
    let mut succeeded = 0;
    let total = receipts.len();
    for receipt in receipts {
        if Box::pin(process(payments, &receipt)).await.is_ok() {
            succeeded += 1;
        }
    }
    Ok((total, succeeded))
}

/// Record a verified dispute: a history row, the review flag, then [`events::PaymentDisputed`].
/// The receipt's claim makes this run once per event.
async fn dispute(
    payments: &Payments,
    owner: &Owner,
    payment: &store::PaymentTransaction,
    event: &WebhookEvent,
) -> Result<WebhookOutcome> {
    let Some(dispute) = event.dispute.clone() else {
        return Ok(WebhookOutcome::Ignored(
            "a dispute event without a dispute".into(),
        ));
    };
    let note = format!("dispute {} {}", dispute.id, dispute.state);
    let id = payment.id;
    let status = payment.status;
    let raw = event.raw.clone();
    let raw_status = event.raw_status.clone();
    payments
        .in_storage(owner, async move {
            store::record_event(
                id,
                Some(status),
                status,
                store::Source::Webhook,
                Some(&raw_status),
                Some(&note),
                &raw,
            )
            .await?;
            store::flag_review(id, &format!("dispute: {} ({})", dispute.id, dispute.state)).await
        })
        .await?;
    let updated = payments
        .in_storage(owner, store::find_id(id))
        .await?
        .unwrap_or_else(|| payment.clone());
    dispatch_in(
        owner,
        events::PaymentDisputed {
            payment: updated,
            dispute: event
                .dispute
                .clone()
                .unwrap_or_else(|| crate::gateway::Dispute::new("", "")),
            amount: event.amount.clone(),
        },
    )
    .await;
    Ok(WebhookOutcome::Processed {
        reference: payment.reference.clone(),
    })
}
