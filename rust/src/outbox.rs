//! The event outbox: written inside the settlement transaction, delivered after the commit.
//!
//! Each change of a payment writes one `payment_outbox` row keyed by the history row of the
//! change (`(tenant_id, dedupe_key)` is unique), so a change is recorded exactly once however
//! many webhooks, inquiries or workers report it. Delivery claims the row (`pending →
//! delivering`, one claimer wins), dispatches its events in the owner's scope and marks it
//! `delivered`; a listener error puts it back to `pending` with the error, and
//! [`Payments::deliver_outbox`] (the `egypay:outbox` command, the reconcile job) tries again.
//!
//! Kinds: `status_changed` (the payment events), `amount_mismatch`, `needs_review`, and `mirror`
//! (sync a payment the central application collected into the beneficiary tenant's payments).

use laravel::time::SignedDuration;
use serde_json::{Value, json};

use crate::error::{Error, Result};
use crate::events::{AmountMismatch, PaymentNeedsReview, Pending, Queued};
use crate::money::{Currency, Money};
use crate::payments::{Payments, Update};
use crate::scope::{Owner, Scope};
use crate::status::PaymentStatus;
use crate::store::{self, OutboxEntry, PaymentTransaction, Source};

/// A claimed row older than this is presumed abandoned (a crashed worker) and claimed again.
const STALE_CLAIM_SECONDS: i64 = 300;
/// Deliveries after which a row is left `failed` for a person.
const MAX_ATTEMPTS: i64 = 25;

/// Outbox rows written in the current transaction, delivered after it commits.
#[derive(Debug, Default)]
#[must_use]
pub(crate) struct Outbox {
    ids: Vec<i64>,
}

impl Outbox {
    async fn write(
        &mut self,
        payment: &PaymentTransaction,
        kind: &str,
        dedupe_key: String,
        payload: &Value,
    ) -> Result<()> {
        if let Some(id) =
            store::insert_outbox(&payment.tenant_id, payment.id, kind, &dedupe_key, payload).await?
        {
            self.ids.push(id);
        }
        Ok(())
    }

    /// The events of a status change (`history` is the history row recording it).
    pub(crate) async fn status_changed(
        &mut self,
        payment: &PaymentTransaction,
        from: PaymentStatus,
        source: Source,
        refunded: Option<Money>,
        refund_reference: Option<&str>,
        history: i64,
    ) -> Result<()> {
        let payload = json!({
            "from": from.as_str(),
            "to": payment.status.as_str(),
            "source": source.as_str(),
            "refunded_minor": refunded.as_ref().map(|money| money.minor),
            "refund_reference": refund_reference,
        });
        self.write(
            payment,
            "status_changed",
            format!("change:{history}"),
            &payload,
        )
        .await?;
        if !payment.beneficiary_id.is_empty() && !payment.is_mirror() {
            self.write(
                payment,
                "mirror",
                format!("mirror:{history}"),
                &json!({ "beneficiary_id": payment.beneficiary_id }),
            )
            .await?;
        }
        Ok(())
    }

    /// A new payment collected on a tenant's behalf: show it to the tenant from the start.
    pub(crate) async fn mirror(
        &mut self,
        payment: &PaymentTransaction,
        history: i64,
    ) -> Result<()> {
        if payment.beneficiary_id.is_empty() || payment.is_mirror() {
            return Ok(());
        }
        self.write(
            payment,
            "mirror",
            format!("mirror:{history}"),
            &json!({ "beneficiary_id": payment.beneficiary_id }),
        )
        .await
    }

    /// An amount mismatch.
    pub(crate) async fn mismatch(
        &mut self,
        payment: &PaymentTransaction,
        update: &Update,
        history: i64,
    ) -> Result<()> {
        let payload = json!({
            "received_minor": update.amount.as_ref().map(|money| money.minor),
            "received_currency": update.amount.as_ref().map(|money| money.currency.code()),
            "reported_status": update.status.as_str(),
            "source": update.source.as_str(),
        });
        self.write(
            payment,
            "amount_mismatch",
            format!("mismatch:{history}"),
            &payload,
        )
        .await
    }

    /// A payment that needs review.
    pub(crate) async fn review(
        &mut self,
        payment: &PaymentTransaction,
        reason: &str,
        history: i64,
    ) -> Result<()> {
        self.write(
            payment,
            "needs_review",
            format!("review:{history}"),
            &json!({ "reason": reason }),
        )
        .await
    }
}

fn text<'a>(payload: &'a Value, key: &str) -> Option<&'a str> {
    payload.get(key).and_then(Value::as_str)
}

impl Payments {
    /// Deliver outbox rows just written for `owner`, once they are committed. Errors are logged
    /// and left for [`deliver_outbox`](Self::deliver_outbox).
    ///
    /// egypay's own transaction has committed when this runs, but it may have been a savepoint
    /// of the caller's transaction on the same connection: then the rows are delivered once the
    /// caller commits, and never when it rolls back (which removes them). Delivered inside the
    /// caller's transaction, a row would be marked delivered before its listeners ran (the
    /// framework holds them until the commit), so a listener failing then would never be retried.
    pub(crate) async fn deliver(&self, owner: &Owner, outbox: Outbox) {
        if outbox.ids.is_empty() {
            return;
        }
        let payments = self.clone();
        let later = owner.clone();
        let deferred = self
            .in_storage(owner, async move {
                if !laravel::db::in_transaction().unwrap_or(false) {
                    return Ok(Some(outbox));
                }
                laravel::db::after_commit(move || async move {
                    payments.deliver_now(&later, outbox).await;
                    Ok(())
                })
                .await?;
                Ok(None)
            })
            .await;
        match deferred {
            Ok(Some(outbox)) => self.deliver_now(owner, outbox).await,
            Ok(None) => {}
            Err(error) => {
                tracing::error!(owner = %owner, error = %error, "egypay could not defer an outbox delivery to the commit");
            }
        }
    }

    async fn deliver_now(&self, owner: &Owner, outbox: Outbox) {
        for id in outbox.ids {
            if let Err(error) = self.deliver_one(owner, id).await {
                tracing::error!(owner = %owner, outbox = id, error = %error, "egypay could not deliver an outbox row");
            }
        }
    }

    /// Claim, dispatch and finish one row; `false` when another worker had it or it failed.
    async fn deliver_one(&self, owner: &Owner, id: i64) -> Result<bool> {
        let Some(entry) = self
            .in_storage(owner, store::claim_outbox(id, STALE_CLAIM_SECONDS))
            .await?
        else {
            return Ok(false);
        };
        let outcome = self.dispatch_entry(&entry).await;
        let error = outcome.as_ref().err().map(ToString::to_string);
        self.in_storage(
            owner,
            store::finish_outbox(id, error.as_deref(), MAX_ATTEMPTS),
        )
        .await?;
        if let Some(error) = &error {
            tracing::warn!(outbox = id, kind = %entry.kind, error = %error, "egypay outbox delivery failed; it will be retried");
        }
        Ok(error.is_none())
    }

    async fn dispatch_entry(&self, entry: &OutboxEntry) -> Result<()> {
        let owner = Owner::from_key(&entry.tenant_id);
        let payload: Value = serde_json::from_str(&entry.payload).unwrap_or(Value::Null);
        let payment_id = entry.payment_transaction_id;
        let mut payment = self
            .in_storage(&owner, store::find_id(payment_id))
            .await?
            .ok_or_else(|| Error::NotFound(format!("payment #{payment_id}")))?;
        let mut pending = Pending::default();
        match entry.kind.as_str() {
            "status_changed" => {
                let from = text(&payload, "from")
                    .and_then(|status| status.parse().ok())
                    .unwrap_or(payment.status);
                if let Some(to) = text(&payload, "to").and_then(|status| status.parse().ok()) {
                    // The event describes this change, even if the payment moved on since.
                    payment.status = to;
                }
                let source = text(&payload, "source")
                    .and_then(Source::parse)
                    .unwrap_or(Source::Manual);
                let refunded = payload
                    .get("refunded_minor")
                    .and_then(Value::as_i64)
                    .map(|minor| Money::new(minor, payment.amount.currency.clone()));
                let refund = match text(&payload, "refund_reference") {
                    Some(reference) => {
                        self.in_storage(&owner, store::find_refund(&entry.tenant_id, reference))
                            .await?
                    }
                    None => None,
                };
                pending.status_changed(&payment, from, source, refunded, refund);
            }
            "amount_mismatch" => {
                let received = match (
                    payload.get("received_minor").and_then(Value::as_i64),
                    text(&payload, "received_currency"),
                ) {
                    (Some(minor), Some(code)) => Some(Money::new(minor, Currency::new(code)?)),
                    _ => None,
                };
                pending.push(Queued::Mismatch(AmountMismatch {
                    expected: payment.amount.clone(),
                    received,
                    reported_status: text(&payload, "reported_status")
                        .and_then(|status| status.parse().ok())
                        .unwrap_or(PaymentStatus::Pending),
                    source: text(&payload, "source")
                        .and_then(Source::parse)
                        .unwrap_or(Source::Webhook),
                    payment,
                }));
            }
            "needs_review" => {
                pending.push(Queued::Review(PaymentNeedsReview {
                    reason: text(&payload, "reason").unwrap_or_default().to_owned(),
                    payment,
                }));
            }
            "mirror" => return self.sync_mirror(&payment).await,
            other => {
                tracing::warn!(kind = other, "egypay skipped an unknown outbox row");
                return Ok(());
            }
        }
        Scope::from(owner)
            .run(pending.dispatch())
            .await?
            .map_err(|error| Error::Framework(format!("an event listener failed: {error}")))
    }

    /// Bring the beneficiary tenant's mirror of a payment the central application collected up to
    /// date: create it on first sight, then apply the central status and refunded total forward
    /// only. The mirror's own outbox rows raise the tenant's events in the tenant's scope.
    ///
    /// Boxed: `apply → deliver → sync_mirror → apply` is recursive (one level deep: a mirror never
    /// mirrors again).
    fn sync_mirror<'a>(
        &'a self,
        central: &'a PaymentTransaction,
    ) -> std::pin::Pin<Box<dyn Future<Output = Result<()>> + Send + 'a>> {
        Box::pin(self.sync_mirror_inner(central))
    }

    async fn sync_mirror_inner(&self, central: &PaymentTransaction) -> Result<()> {
        if central.beneficiary_id.is_empty() {
            return Ok(());
        }
        let tenant = Owner::Tenant(central.beneficiary_id.clone());
        let tenant_id = central.beneficiary_id.clone();
        let snapshot = central.clone();
        let mirror_id = self
            .in_storage(&tenant, async move {
                if store::find_mirror(&tenant_id, &snapshot.reference)
                    .await?
                    .is_none()
                {
                    store::insert_mirror(&tenant_id, &snapshot).await?;
                }
                store::find_mirror(&tenant_id, &snapshot.reference)
                    .await?
                    .map(|mirror| mirror.id)
                    .ok_or_else(|| Error::NotFound(format!("mirror of `{}`", snapshot.reference)))
            })
            .await?;
        let mut update = Update::status(central.status, Source::Mirror);
        update.refunded = Some(central.refunded.clone());
        update.transaction_id.clone_from(&central.transaction_id);
        update
            .provider_reference
            .clone_from(&central.provider_reference);
        update.method.clone_from(&central.method);
        update.note = Some(format!(
            "collected by the central application as {}",
            central.reference
        ));
        self.apply(&tenant, mirror_id, update).await?;
        Ok(())
    }

    /// Deliver this scope's outbox rows still pending (or abandoned mid-delivery) after
    /// `older_than`, at most `limit`. Returns (tried, delivered).
    ///
    /// # Errors
    ///
    /// Database errors.
    pub async fn deliver_outbox(
        &self,
        older_than: SignedDuration,
        limit: u64,
    ) -> Result<(usize, usize)> {
        let owner = self.owner();
        let before = store::now() - older_than;
        let rows = self
            .in_storage(
                &owner,
                store::pending_outbox(Some(owner.key()), before, limit),
            )
            .await?;
        let mut delivered = 0;
        for row in &rows {
            if self.deliver_one(&owner, row.id).await.unwrap_or(false) {
                delivered += 1;
            }
        }
        Ok((rows.len(), delivered))
    }
}
