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
    /// The tenant key (`""` for central).
    pub tenant_key: String,
}

impl ProcessWebhook {
    /// A job for a receipt.
    #[must_use]
    pub fn new(receipt_id: i64, tenant_key: impl Into<String>) -> Self {
        Self {
            receipt_id,
            tenant_key: tenant_key.into(),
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
        crate::scope::in_tenant(&self.tenant_key, async move {
            let payments = Payments::current().await?;
            crate::webhook::process_receipt(&payments, receipt_id).await?;
            Ok::<_, crate::Error>(())
        })
        .await??;
        Ok(())
    }
}
