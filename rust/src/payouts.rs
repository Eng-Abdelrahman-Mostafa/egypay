//! Payouts: sending money out (a seller's earnings, a refund to a wallet).
//!
//! [`PayoutGateway`] is the driver interface; [`FakePayouts`] is the only built-in driver.
//! No Egyptian gateway publishes a payout API whose request and callback signatures can be
//! verified against official code, so egypay ships no real payout driver yet: implement the trait
//! for your provider and register it with [`Egypay::extend_payouts`](crate::Egypay::extend_payouts).
//!
//! [`Payouts`] stores every payout (`payment_payouts`) under an idempotency key before calling the
//! provider, so a retried request never pays twice, and keeps the destination encrypted with the
//! application key.

use std::sync::{Arc, Mutex, PoisonError};

use async_trait::async_trait;
use laravel::db::{Values, col};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::config::DriverConfig;
use crate::error::{Error, Result};
use crate::money::{Currency, Money};
use crate::scope::Owner;
use crate::store::{self, PAYOUTS};

/// Where a payout goes.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct PayoutRequest {
    /// The amount.
    pub amount: Money,
    /// `wallet`, `bank`, `card`, `instapay`, … (the driver decides what it accepts).
    pub method: String,
    /// The recipient's account: wallet number, IBAN, card token. Stored encrypted.
    pub destination: String,
    /// The recipient's name.
    pub recipient_name: Option<String>,
    /// Your idempotency key: the same key returns the first payout.
    pub idempotency_key: String,
    /// Driver-specific fields (bank code, …).
    pub options: serde_json::Map<String, Value>,
}

impl std::fmt::Debug for PayoutRequest {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PayoutRequest")
            .field("amount", &self.amount)
            .field("method", &self.method)
            .field("destination", &hint(&self.destination))
            .field("idempotency_key", &self.idempotency_key)
            .finish_non_exhaustive()
    }
}

impl PayoutRequest {
    /// A payout of `amount` by `method` to `destination`, idempotent on `idempotency_key`.
    #[must_use]
    pub fn new(
        amount: Money,
        method: impl Into<String>,
        destination: impl Into<String>,
        idempotency_key: impl Into<String>,
    ) -> Self {
        Self {
            amount,
            method: method.into(),
            destination: destination.into(),
            recipient_name: None,
            idempotency_key: idempotency_key.into(),
            options: serde_json::Map::new(),
        }
    }

    /// Set the recipient's name.
    #[must_use]
    pub fn recipient_name(mut self, name: impl Into<String>) -> Self {
        self.recipient_name = Some(name.into());
        self
    }
}

/// A payout's state at the provider.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum PayoutStatus {
    /// Accepted, not finished.
    Pending,
    /// The money arrived.
    Succeeded,
    /// Refused or reversed.
    Failed,
}

impl PayoutStatus {
    /// `pending`, `succeeded` or `failed`.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Pending => "pending",
            Self::Succeeded => "succeeded",
            Self::Failed => "failed",
        }
    }

    fn parse(value: &str) -> Self {
        match value {
            "succeeded" => Self::Succeeded,
            "failed" => Self::Failed,
            _ => Self::Pending,
        }
    }
}

/// What a payout driver reports.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct PayoutResult {
    /// The status.
    pub status: PayoutStatus,
    /// The provider's id for the transfer.
    pub provider_reference: Option<String>,
    /// The provider's answer, redacted.
    pub raw: Value,
}

impl PayoutResult {
    /// A result with a status.
    #[must_use]
    pub fn new(status: PayoutStatus) -> Self {
        Self {
            status,
            provider_reference: None,
            raw: Value::Null,
        }
    }
}

/// A payout provider.
#[async_trait]
pub trait PayoutGateway: Send + Sync + 'static {
    /// The driver name.
    fn name(&self) -> &'static str;

    /// Send money. `reference` is egypay's unique reference for this payout (send it as the
    /// provider's merchant transfer id so a retry is recognised).
    async fn send(
        &self,
        config: &DriverConfig,
        reference: &str,
        request: &PayoutRequest,
    ) -> Result<PayoutResult>;

    /// Ask the provider for a payout's state.
    async fn status(
        &self,
        config: &DriverConfig,
        reference: &str,
        provider_reference: Option<&str>,
    ) -> Result<PayoutResult>;
}

#[derive(Debug, Default)]
struct FakeState {
    sent: Vec<(String, PayoutRequest)>,
    statuses: std::collections::BTreeMap<String, PayoutStatus>,
    fail_next: Option<Error>,
}

/// An in-memory payout driver for tests. Clones share state.
#[derive(Debug, Clone, Default)]
pub struct FakePayouts {
    state: Arc<Mutex<FakeState>>,
}

impl FakePayouts {
    /// A fresh fake.
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    fn state(&self) -> std::sync::MutexGuard<'_, FakeState> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Make the next call fail.
    pub fn fail_next(&self, error: Error) {
        self.state().fail_next = Some(error);
    }

    /// Make status checks for `reference` report `status`.
    pub fn set_status(&self, reference: &str, status: PayoutStatus) {
        self.state().statuses.insert(reference.to_owned(), status);
    }

    /// The payouts sent, as `(reference, request)`.
    #[must_use]
    pub fn sent(&self) -> Vec<(String, PayoutRequest)> {
        self.state().sent.clone()
    }
}

#[async_trait]
impl PayoutGateway for FakePayouts {
    fn name(&self) -> &'static str {
        "fake"
    }

    async fn send(
        &self,
        _config: &DriverConfig,
        reference: &str,
        request: &PayoutRequest,
    ) -> Result<PayoutResult> {
        let mut state = self.state();
        if let Some(error) = state.fail_next.take() {
            return Err(error);
        }
        state.sent.push((reference.to_owned(), request.clone()));
        let status = state
            .statuses
            .get(reference)
            .copied()
            .unwrap_or(PayoutStatus::Pending);
        Ok(PayoutResult {
            status,
            provider_reference: Some(format!("fake_payout_{reference}")),
            raw: json!({"status": status.as_str()}),
        })
    }

    async fn status(
        &self,
        _config: &DriverConfig,
        reference: &str,
        _provider_reference: Option<&str>,
    ) -> Result<PayoutResult> {
        let mut state = self.state();
        if let Some(error) = state.fail_next.take() {
            return Err(error);
        }
        let status = state
            .statuses
            .get(reference)
            .copied()
            .unwrap_or(PayoutStatus::Pending);
        Ok(PayoutResult::new(status))
    }
}

/// The built-in payout drivers.
pub(crate) fn built_in() -> Vec<Arc<dyn PayoutGateway>> {
    vec![Arc::new(FakePayouts::new())]
}

/// A stored payout.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, laravel::db::FromRow)]
#[non_exhaustive]
pub struct Payout {
    /// Row id.
    pub id: i64,
    /// The owner (`""` for central).
    pub tenant_id: String,
    /// The driver config name.
    pub provider: String,
    /// egypay's reference (`po_…`).
    pub reference: String,
    /// Your idempotency key.
    pub idempotency_key: String,
    /// Amount in minor units.
    pub amount_minor: i64,
    /// Currency code.
    pub currency: String,
    /// The method.
    pub method: String,
    /// The destination, encrypted (never serialized).
    #[serde(skip)]
    pub destination: String,
    /// A masked destination for display (`…1234`).
    pub destination_hint: Option<String>,
    /// `pending`, `succeeded` or `failed`.
    pub status: String,
    /// The provider's id.
    pub provider_reference: Option<String>,
    /// The provider's answer.
    pub raw: Option<String>,
    /// The last error.
    pub last_error: Option<String>,
    /// When it finished.
    pub completed_at: Option<laravel::time::Timestamp>,
    /// Created.
    pub created_at: Option<laravel::time::Timestamp>,
    /// Updated.
    pub updated_at: Option<laravel::time::Timestamp>,
}

impl Payout {
    /// The amount.
    ///
    /// # Errors
    ///
    /// An unknown currency code.
    pub fn amount(&self) -> Result<Money> {
        Ok(Money::new(
            self.amount_minor,
            Currency::new(&self.currency)?,
        ))
    }

    /// The status.
    #[must_use]
    pub fn payout_status(&self) -> PayoutStatus {
        PayoutStatus::parse(&self.status)
    }
}

fn hint(destination: &str) -> String {
    let chars: Vec<char> = destination.chars().collect();
    let tail: String = chars[chars.len().saturating_sub(4)..].iter().collect();
    format!("…{tail}")
}

/// Stored, idempotent payouts for an owner.
#[derive(Debug, Clone)]
pub struct Payouts {
    payments: crate::Payments,
}

impl Payouts {
    /// Payouts over `payments`' manager and scope.
    #[must_use]
    pub fn new(payments: crate::Payments) -> Self {
        Self { payments }
    }

    async fn find_by_key(&self, owner: &Owner, key: &str) -> Result<Option<Payout>> {
        let owner_key = owner.key().to_owned();
        let key = key.to_owned();
        self.payments
            .in_storage(owner, async move {
                Ok(store::table(PAYOUTS)
                    .filter(col("tenant_id").eq(owner_key) & col("idempotency_key").eq(key))
                    .first::<Payout>()
                    .await?)
            })
            .await
    }

    /// A payout by egypay reference.
    ///
    /// # Errors
    ///
    /// Database errors.
    pub async fn find(&self, reference: &str) -> Result<Option<Payout>> {
        let owner = self.payments.owner();
        let owner_key = owner.key().to_owned();
        let reference = reference.to_owned();
        self.payments
            .in_storage(&owner, async move {
                Ok(store::table(PAYOUTS)
                    .filter(col("tenant_id").eq(owner_key) & col("reference").eq(reference))
                    .first::<Payout>()
                    .await?)
            })
            .await
    }

    /// Send a payout through `provider`. The same idempotency key returns the first payout
    /// without calling the provider again (a different amount, currency or destination is
    /// [`Error::IdempotencyConflict`]). A provider error that leaves the outcome unknown keeps
    /// the payout `pending` for [`sync`](Self::sync); a clear refusal marks it `failed`.
    ///
    /// # Errors
    ///
    /// Validation, driver and database errors.
    pub async fn send(&self, provider: &str, request: PayoutRequest) -> Result<Payout> {
        if request.amount.minor <= 0 {
            return Err(Error::InvalidRequest("a payout must be positive".into()));
        }
        if request.idempotency_key.is_empty() || request.destination.is_empty() {
            return Err(Error::InvalidRequest(
                "a payout needs a destination and an idempotency key".into(),
            ));
        }
        let owner = self.payments.owner();
        let egypay = self.payments.egypay();
        let config = egypay.driver_for(&owner, provider).await?.config().clone();
        let gateway = egypay.payout_gateway(&config.driver)?;
        let crypt = crate::crypt::app_encrypter()?;

        if let Some(existing) = self.find_by_key(&owner, &request.idempotency_key).await? {
            let same_destination = crypt
                .decrypt_string(&existing.destination)
                .is_ok_and(|destination| destination == request.destination);
            if existing.amount_minor != request.amount.minor
                || existing.currency != request.amount.currency.code()
                || !same_destination
            {
                return Err(Error::IdempotencyConflict(request.idempotency_key.clone()));
            }
            return Ok(existing);
        }

        // As every provider call (R52): a slow provider would hold egypay's row locks.
        crate::manager::outside_transaction(provider)?;
        let reference = format!("po_{}", &crate::checkout::new_reference()[4..]);
        let destination = crypt
            .encrypt_string(&request.destination)
            .map_err(|error| {
                Error::Config(format!("cannot encrypt a payout destination: {error}"))
            })?;
        let now = store::now();
        let values = Values::new()
            .set("tenant_id", owner.key().to_owned())
            .set("provider", provider.to_owned())
            .set("reference", reference.clone())
            .set("idempotency_key", request.idempotency_key.clone())
            .set("amount_minor", request.amount.minor)
            .set("currency", request.amount.currency.code().to_owned())
            .set("method", request.method.clone())
            .set("destination", destination)
            .set("destination_hint", hint(&request.destination))
            .set("status", "pending".to_owned())
            .set("created_at", now)
            .set("updated_at", now);
        let inserted = self
            .payments
            .in_storage(&owner, async move {
                Ok(store::table(PAYOUTS).insert_or_ignore(values).await?)
            })
            .await?;
        if inserted == 0 {
            // Lost a race on the idempotency key.
            return self
                .find_by_key(&owner, &request.idempotency_key)
                .await?
                .ok_or_else(|| Error::IdempotencyConflict(request.idempotency_key.clone()));
        }

        let result = gateway.send(&config, &reference, &request).await;
        let update = match &result {
            Ok(result) => Values::new()
                .set("status", result.status.as_str().to_owned())
                .set("provider_reference", result.provider_reference.clone())
                .set("raw", store::json_text(&result.raw)),
            Err(error) if error.is_ambiguous() => {
                Values::new().set("last_error", error.to_string())
            }
            Err(error) => Values::new()
                .set("status", "failed".to_owned())
                .set("last_error", error.to_string()),
        };
        let finished = matches!(&result, Ok(result) if result.status != PayoutStatus::Pending);
        self.update(&owner, &reference, update, finished).await?;
        result?;
        self.find(&reference)
            .await?
            .ok_or_else(|| Error::NotFound(format!("payout `{reference}`")))
    }

    async fn update(
        &self,
        owner: &Owner,
        reference: &str,
        values: Values,
        finished: bool,
    ) -> Result<()> {
        let owner_key = owner.key().to_owned();
        let reference = reference.to_owned();
        let now = store::now();
        let values = if finished {
            values.set("completed_at", now)
        } else {
            values
        };
        self.payments
            .in_storage(owner, async move {
                store::table(PAYOUTS)
                    .filter(
                        col("tenant_id").eq(owner_key)
                            & col("reference").eq(reference)
                            & col("status").eq("pending".to_owned()),
                    )
                    .update(values.set("updated_at", now))
                    .await?;
                Ok(())
            })
            .await
    }

    /// Ask the provider for a pending payout's state and record it (a finished payout never
    /// changes again).
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`], driver and database errors.
    pub async fn sync(&self, reference: &str) -> Result<Payout> {
        let payout = self
            .find(reference)
            .await?
            .ok_or_else(|| Error::NotFound(format!("payout `{reference}`")))?;
        if payout.payout_status() != PayoutStatus::Pending {
            return Ok(payout);
        }
        let owner = self.payments.owner();
        let egypay = self.payments.egypay();
        let config = egypay
            .driver_for(&owner, &payout.provider)
            .await?
            .config()
            .clone();
        let gateway = egypay.payout_gateway(&config.driver)?;
        crate::manager::outside_transaction(&payout.provider)?;
        let result = gateway
            .status(
                &config,
                &payout.reference,
                payout.provider_reference.as_deref(),
            )
            .await?;
        let finished = result.status != PayoutStatus::Pending;
        self.update(
            &owner,
            reference,
            Values::new()
                .set("status", result.status.as_str().to_owned())
                .set("raw", store::json_text(&result.raw)),
            finished,
        )
        .await?;
        self.find(reference)
            .await?
            .ok_or_else(|| Error::NotFound(format!("payout `{reference}`")))
    }
}

impl crate::Payments {
    /// Payouts for this scope.
    #[must_use]
    pub fn payouts(&self) -> Payouts {
        Payouts::new(self.clone())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn destinations_are_masked_in_debug_output() {
        let request = PayoutRequest::new(Money::egp(100), "wallet", "01001234567", "k");
        let debug = format!("{request:?}");
        assert!(debug.contains("…4567"));
        assert!(!debug.contains("01001234567"));
        assert_eq!(PayoutStatus::parse("succeeded"), PayoutStatus::Succeeded);
        assert_eq!(PayoutStatus::parse("weird"), PayoutStatus::Pending);
    }
}
