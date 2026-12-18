//! Saved cards: a checkout with [`CheckoutRequest::save_card`] asks the gateway to keep the card;
//! when the payment settles with a verified card token (signed webhook or inquiry), egypay stores
//! it (`payment_saved_cards`, token encrypted with the application key, one row per token) for
//! the customer ([`Customer::id`](crate::checkout::Customer::id)). Later charges go through
//! [`Payments::charge_saved_card`], on the gateway that saved the card, with the same checks and
//! events as any payment.

use laravel::db::{Values, col};
use serde::Serialize;
use sha2::{Digest as _, Sha256};

use crate::checkout::CheckoutRequest;
use crate::error::{Error, Result};
use crate::gateway::CardToken;
use crate::payments::{Payments, StartedPayment};
use crate::store::{self, CARDS, PaymentTransaction};

/// A card saved for a customer.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, laravel::db::FromRow)]
#[non_exhaustive]
pub struct SavedCard {
    /// Row id.
    pub id: i64,
    /// The owner (`""` for central).
    pub tenant_id: String,
    /// The gateway that saved it (only it can charge it).
    pub provider: String,
    /// The customer id given at checkout.
    pub customer: String,
    /// The payment that saved it.
    pub reference: String,
    /// `active` or `deleted`.
    pub status: String,
    /// The token, encrypted (never serialized).
    #[serde(skip)]
    pub token: Option<String>,
    /// SHA-256 of the token (never serialized).
    #[serde(skip)]
    pub token_hash: Option<String>,
    /// The last four digits.
    pub last_four: Option<String>,
    /// The brand.
    pub brand: Option<String>,
    /// Expiry month.
    pub expiry_month: Option<i64>,
    /// Expiry year.
    pub expiry_year: Option<i64>,
    /// The customer's default card.
    pub is_default: bool,
    /// Created.
    pub created_at: Option<laravel::time::Timestamp>,
    /// Updated.
    pub updated_at: Option<laravel::time::Timestamp>,
    /// The provider's customer the instrument belongs to (needed to charge it at Stripe).
    pub provider_customer: Option<String>,
    /// `card`, or another saved instrument kind (`paypal`).
    pub kind: String,
}

fn customer_id(payment: &PaymentTransaction) -> Option<String> {
    payment
        .customer
        .as_ref()
        .and_then(|customer| customer.get("id"))
        .and_then(serde_json::Value::as_str)
        .filter(|id| !id.is_empty())
        .map(str::to_owned)
}

/// Store the card a paid payment saved (inside the settlement transaction). Only payments that
/// asked to save the card and name a customer keep it; the same token is stored once.
pub(crate) async fn remember(payment: &PaymentTransaction, card: &CardToken) -> Result<()> {
    let asked = payment
        .metadata
        .get("egypay_save_card")
        .and_then(serde_json::Value::as_bool)
        .unwrap_or(false);
    let Some(customer) = customer_id(payment).filter(|_| asked) else {
        return Ok(());
    };
    if card.token.is_empty() {
        return Ok(());
    }
    let hash = hex::encode(Sha256::digest(card.token.as_bytes()));
    let known = store::table(CARDS)
        .filter(
            col("tenant_id").eq(payment.tenant_id.clone())
                & col("provider").eq(payment.provider.clone())
                & col("token_hash").eq(hash.clone()),
        )
        .exists()
        .await?;
    if known {
        return Ok(());
    }
    let token = crate::crypt::app_encrypter()?
        .encrypt_string(&card.token)
        .map_err(|error| Error::Config(format!("cannot encrypt a card token: {error}")))?;
    let now = store::now();
    store::table(CARDS)
        .insert_or_ignore(
            Values::new()
                .set("tenant_id", payment.tenant_id.clone())
                .set("provider", payment.provider.clone())
                .set("customer", customer)
                .set("reference", payment.reference.clone())
                .set("status", "active".to_owned())
                .set("token", token)
                .set("token_hash", hash)
                .set("last_four", card.last_four.clone())
                .set("brand", card.brand.clone())
                .set("expiry_month", card.expiry_month.map(i64::from))
                .set("expiry_year", card.expiry_year.map(i64::from))
                .set("is_default", false)
                .set("provider_customer", card.provider_customer.clone())
                .set("kind", card.kind.clone())
                .set("created_at", now)
                .set("updated_at", now),
        )
        .await?;
    if let Some(provider_customer) = &card.provider_customer {
        remember_provider_customer(payment, provider_customer).await?;
    }
    Ok(())
}

/// Keep the provider's customer id for one of your customers (first one wins).
pub(crate) async fn remember_provider_customer(
    payment: &PaymentTransaction,
    provider_customer: &str,
) -> Result<()> {
    let Some(customer) = customer_id(payment) else {
        return Ok(());
    };
    let now = store::now();
    store::table(store::PROVIDER_CUSTOMERS)
        .insert_or_ignore(
            Values::new()
                .set("tenant_id", payment.tenant_id.clone())
                .set("provider", payment.provider.clone())
                .set("customer", customer)
                .set("provider_customer_id", provider_customer.to_owned())
                .set("created_at", now)
                .set("updated_at", now),
        )
        .await?;
    Ok(())
}

/// The provider's customer id kept for `customer`, if any.
pub(crate) async fn provider_customer(
    tenant_id: &str,
    provider: &str,
    customer: &str,
) -> Result<Option<String>> {
    Ok(store::table(store::PROVIDER_CUSTOMERS)
        .filter(
            col("tenant_id").eq(tenant_id.to_owned())
                & col("provider").eq(provider.to_owned())
                & col("customer").eq(customer.to_owned()),
        )
        .value::<String>("provider_customer_id")
        .await?)
}

/// Whether `payment` already saved a card.
pub(crate) async fn saved_by(payment: &PaymentTransaction) -> Result<bool> {
    Ok(store::table(CARDS)
        .filter(
            col("tenant_id").eq(payment.tenant_id.clone())
                & col("provider").eq(payment.provider.clone())
                & col("reference").eq(payment.reference.clone()),
        )
        .exists()
        .await?)
}

impl Payments {
    /// The active cards saved for `customer` in this scope, newest first.
    ///
    /// # Errors
    ///
    /// Database errors.
    pub async fn saved_cards(&self, customer: &str) -> Result<Vec<SavedCard>> {
        let owner = self.owner();
        let tenant = owner.key().to_owned();
        let customer = customer.to_owned();
        self.in_storage(&owner, async move {
            Ok(store::table(CARDS)
                .filter(
                    col("tenant_id").eq(tenant)
                        & col("customer").eq(customer)
                        & col("status").eq("active".to_owned()),
                )
                .order_by(col("id").desc())
                .get::<SavedCard>()
                .await?)
        })
        .await
    }

    async fn saved_card(&self, id: i64) -> Result<SavedCard> {
        let owner = self.owner();
        let tenant = owner.key().to_owned();
        self.in_storage(&owner, async move {
            store::table(CARDS)
                .filter(
                    col("tenant_id").eq(tenant)
                        & col("id").eq(id)
                        & col("status").eq("active".to_owned()),
                )
                .first::<SavedCard>()
                .await?
                .ok_or_else(|| Error::NotFound(format!("saved card #{id}")))
        })
        .await
    }

    /// Forget a saved card (the token is erased).
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`] and database errors.
    pub async fn delete_saved_card(&self, id: i64) -> Result<()> {
        let card = self.saved_card(id).await?;
        let owner = self.owner();
        self.in_storage(&owner, async move {
            store::table(CARDS)
                .filter(col("id").eq(card.id))
                .update(
                    Values::new()
                        .set("status", "deleted".to_owned())
                        .set("token", None::<String>)
                        .set("updated_at", store::now()),
                )
                .await?;
            Ok(())
        })
        .await
    }

    /// Charge saved card `card_id` of `customer` (the request's customer id must be the card's
    /// customer). Runs on the gateway that saved the card, stored like any checkout.
    ///
    /// # Errors
    ///
    /// [`Error::NotFound`], [`Error::InvalidRequest`] (another customer's card),
    /// [`Error::Unsupported`], provider and database errors.
    pub async fn charge_saved_card(
        &self,
        card_id: i64,
        request: CheckoutRequest,
    ) -> Result<StartedPayment> {
        let card = self.saved_card(card_id).await?;
        if request.customer.id.as_deref() != Some(card.customer.as_str()) {
            return Err(Error::InvalidRequest(
                "the card belongs to another customer".into(),
            ));
        }
        let token = crate::crypt::app_encrypter()?
            .decrypt_string(card.token.as_deref().unwrap_or_default())
            .map_err(|error| Error::Config(format!("cannot decrypt a card token: {error}")))?;
        let mut instrument = CardToken::new(token).kind(card.kind.clone());
        instrument
            .provider_customer
            .clone_from(&card.provider_customer);
        instrument.last_four.clone_from(&card.last_four);
        instrument.brand.clone_from(&card.brand);
        let owner = self.owner();
        Box::pin(self.start(
            &owner,
            &card.provider,
            request,
            None,
            Some(&instrument),
            None,
        ))
        .await
    }
}
