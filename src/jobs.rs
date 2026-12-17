//! The queued webhook processing job.

use crate::payments::Payments;

/// Processes a stored webhook receipt (when `EGYPAY_WEBHOOK_QUEUE=true`), inside the tenant the
/// webhook URL named. Retried with backoff; a receipt that still fails stays `failed` for
/// `egypay:webhooks:retry`.
#[derive(Debug, Clone, laravel::queue::Queueable)]
#[non_exhaustive]
pub struct ProcessWebhook {
    /// The receipt row.
    pub receipt_id: i64,
    /// The owner (`""` for central).
    pub tenant_id: String,
}

impl ProcessWebhook {
    /// A job for a receipt.
    #[must_use]
    pub fn new(receipt_id: i64, tenant_id: impl Into<String>) -> Self {
        Self {
            receipt_id,
            tenant_id: tenant_id.into(),
        }
    }
}

#[laravel::queue::job(
    name = "egypay.process_webhook",
    tries = 5,
    backoff = [10.seconds(), 1.minutes(), 5.minutes(), 30.minutes()]
)]
impl ProcessWebhook {
    async fn handle(self) -> laravel::Result<()> {
        let receipt_id = self.receipt_id;
        let scope = crate::Scope::from(crate::Owner::from_key(&self.tenant_id));
        scope
            .run(async {
                let payments = Payments::current().await?.scope(scope.clone());
                crate::webhook::process_receipt(&payments, receipt_id).await?;
                Ok::<_, crate::Error>(())
            })
            .await??;
        Ok(())
    }
}

/// Delivers outbox rows whose delivery failed, and reconciles open payments, for one owner.
/// Schedule it (or the `egypay:outbox` / `egypay:reconcile` commands) every few minutes.
#[derive(Debug, Clone, laravel::queue::Queueable)]
#[non_exhaustive]
pub struct Reconcile {
    /// The owner (`""` for central).
    pub tenant_id: String,
}

impl Reconcile {
    /// A job for one owner.
    #[must_use]
    pub fn new(tenant_id: impl Into<String>) -> Self {
        Self {
            tenant_id: tenant_id.into(),
        }
    }
}

#[laravel::queue::job(name = "egypay.reconcile", tries = 3, backoff = [1.minutes(), 5.minutes()])]
impl Reconcile {
    async fn handle(self) -> laravel::Result<()> {
        let scope = crate::Scope::from(crate::Owner::from_key(&self.tenant_id));
        scope
            .run(async {
                let payments = Payments::current().await?.scope(scope.clone());
                let minutes = payments.egypay().config().reconcile_after_minutes;
                let minutes = i64::try_from(minutes.min(52_560_000)).unwrap_or(52_560_000);
                payments
                    .reconcile(laravel::time::SignedDuration::from_mins(minutes), 500)
                    .await?;
                Ok::<_, crate::Error>(())
            })
            .await??;
        Ok(())
    }
}
