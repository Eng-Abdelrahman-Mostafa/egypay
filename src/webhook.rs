//! The webhook pipeline.
//!
//! 1. Resolve the driver and the current scope's credentials (unknown driver: 404; missing
//!    credentials: 401).
//! 2. Verify the signature over the raw bytes and normalise the event (missing or bad: 401).
//!    Nothing is read from an unverified request.
//! 3. Reject a signed timestamp older than the tolerance, when one is configured.
//! 4. Store a receipt under the unique (provider, tenant, event key). A repeat of an event that
//!    was already processed is acknowledged without processing it again.
//! 5. Process now, or in [`ProcessWebhook`](crate::jobs::ProcessWebhook) when queued: find the
//!    payment by the event's signed identifiers within the tenant **and** provider, confirm with an
//!    inquiry when the driver's signature doesn't cover the outcome, then apply the status with
//!    the amount check under a row lock.
//! 6. Answer with the driver's acknowledgement (PaySky's JSON, `{"received":true}` elsewhere).
//!
//! A processing failure answers 500 so the provider retries, and leaves the receipt `failed` for
//! `egypay:webhooks:retry`.

use crate::error::Operation;
use crate::error::{Error, Result};
use crate::events::{self, WebhookReceived, WebhookRejected};
use crate::gateway::{IncomingRequest, WebhookEvent, WebhookKind};
use crate::payments::{Payments, Update, tenant_key};
use crate::store::{self, WebhookReceipt};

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
            tenant_key: tenant.to_owned(),
            reason,
            status,
        },
    )
}

/// Run the pipeline for a webhook to `provider` in the current scope.
pub async fn handle(
    payments: &Payments,
    provider: &str,
    request: &IncomingRequest,
) -> WebhookResponse {
    let tenant = tenant_key();
    match verify(payments, provider, request).await {
        Ok((ack, event)) => receive(payments, provider, &tenant, ack, event).await,
        Err(error) => {
            let (response, event) = reject(provider, &tenant, &error);
            events::dispatch(event).await;
            response
        }
    }
}

async fn verify(
    payments: &Payments,
    provider: &str,
    request: &IncomingRequest,
) -> Result<(crate::gateway::WebhookAck, WebhookEvent)> {
    let driver = payments.egypay().driver(provider).await?;
    let event = driver.parse_webhook(request)?;
    let tolerance = payments.egypay().config().webhook.tolerance_seconds;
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
    provider: &str,
    tenant: &str,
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

    let stored = async {
        let fresh = store::insert_receipt(tenant, provider, &event).await?;
        let receipt = store::find_receipt(tenant, provider, &event.event_key)
            .await?
            .ok_or_else(|| Error::NotFound("webhook receipt".into()))?;
        Ok::<_, Error>((fresh, receipt))
    }
    .await;
    let (fresh, receipt) = match stored {
        Ok(stored) => stored,
        Err(error) => {
            tracing::error!(provider, error = %error, "egypay could not store a webhook receipt");
            return failed(error.to_string());
        }
    };
    events::dispatch(WebhookReceived {
        provider: provider.to_owned(),
        tenant_key: tenant.to_owned(),
        event: event.clone(),
        duplicate: !fresh,
    })
    .await;

    if !fresh && matches!(receipt.status.as_str(), "processed" | "ignored") {
        return respond(WebhookOutcome::Duplicate);
    }

    let config = payments.egypay().config();
    if config.webhook.queue {
        let queued = crate::jobs::ProcessWebhook {
            receipt_id: receipt.id,
            tenant_key: tenant.to_owned(),
        }
        .dispatch()
        .on_queue(config.webhook.queue_name.clone())
        .await;
        return match queued {
            Ok(_) => respond(WebhookOutcome::Queued),
            Err(error) => failed(error.to_string()),
        };
    }

    match process(payments, &receipt).await {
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
    let receipt = store::find_receipt_id(receipt_id)
        .await?
        .ok_or_else(|| Error::NotFound(format!("webhook receipt #{receipt_id}")))?;
    if matches!(receipt.status.as_str(), "processed" | "ignored") {
        return Ok(WebhookOutcome::Duplicate);
    }
    process(payments, &receipt).await
}

async fn process(payments: &Payments, receipt: &WebhookReceipt) -> Result<WebhookOutcome> {
    let result = process_inner(payments, receipt).await;
    match &result {
        Ok(WebhookOutcome::Processed { reference }) => {
            store::mark_receipt(receipt.id, "processed", Some(reference), None).await?;
        }
        Ok(WebhookOutcome::AmountMismatch { reference }) => {
            store::mark_receipt(
                receipt.id,
                "processed",
                Some(reference),
                Some("amount mismatch"),
            )
            .await?;
        }
        Ok(WebhookOutcome::Ignored(reason)) => {
            store::mark_receipt(receipt.id, "ignored", None, Some(reason)).await?;
        }
        Ok(_) => {}
        Err(error) => {
            tracing::error!(
                provider = %receipt.provider,
                receipt = receipt.id,
                error = %error,
                "egypay webhook processing failed"
            );
            store::mark_receipt(receipt.id, "failed", None, Some(&error.to_string())).await?;
        }
    }
    result
}

async fn process_inner(payments: &Payments, receipt: &WebhookReceipt) -> Result<WebhookOutcome> {
    let event = receipt.event()?;
    let payment = store::find_for_provider(
        &receipt.tenant_key,
        &receipt.provider,
        event.reference.as_deref(),
        event.provider_reference.as_deref(),
        event.transaction_id.as_deref(),
    )
    .await?;
    let Some(payment) = payment else {
        return Ok(WebhookOutcome::Ignored(
            "no payment of this tenant and provider matches the webhook".into(),
        ));
    };
    let driver = payments.egypay().driver(&receipt.provider).await?;
    let capabilities = driver.capabilities();
    // A refund or void event carries the refund's amount, not the payment's totals: when the
    // provider can be asked, its inquiry settles the totals instead.
    let trust_payload = capabilities.signature_covers_outcome
        && (event.kind == WebhookKind::Payment || !capabilities.supports(Operation::Inquire));
    let applied = if trust_payload {
        payments
            .apply(payment.id, Update::from_webhook(&event))
            .await?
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

/// Reprocess failed (or never processed) receipts last touched more than `older_than` ago.
/// Returns (retried, succeeded).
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
    let before = store::now() - older_than;
    let receipts = store::retryable_receipts(&tenant_key(), before, limit, max_attempts).await?;
    let mut succeeded = 0;
    let total = receipts.len();
    for receipt in receipts {
        if process(payments, &receipt).await.is_ok() {
            succeeded += 1;
        }
    }
    Ok((total, succeeded))
}
