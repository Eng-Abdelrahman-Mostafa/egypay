//! Egyptian and international payment gateways behind one interface, with rule-based routing and
//! multi-currency checkout, for [Laravel Rust](https://github.com/laravel/rust-framework).

#![forbid(unsafe_code)]
// Amounts in tests are written as pounds_piasters (`150_25` is 150.25 EGP).
#![cfg_attr(test, allow(clippy::inconsistent_digit_grouping))]
#![warn(missing_docs)]

pub mod cards;
pub mod checkout;
pub mod commands;
pub mod config;
pub mod credentials;
pub mod crypt;
pub mod drivers;
pub mod error;
pub mod events;
pub mod fees;
pub mod fx;
pub mod gateway;
pub mod http;
pub mod intents;
pub mod jobs;
pub mod keys;
pub mod manager;
pub mod method;
pub mod migrations;
pub mod money;
pub mod outbox;
pub mod overrides;
pub mod payments;
pub mod payouts;
pub mod provider;
mod routed;
pub mod routes;
pub mod routing;
pub mod routing_admin;
pub mod scope;
pub mod secret;
pub mod settings;
pub mod settings_credentials;
pub mod signature;
pub mod status;
pub mod store;
#[cfg(feature = "tenancy")]
pub mod tenancy;
pub mod testing;
pub mod webhook;

pub use cards::SavedCard;
pub use checkout::{Checkout, CheckoutAction, CheckoutRequest, Customer, Item, Language};
pub use config::{AmountPolicy, DriverConfig, EgypayConfig, Mode, Storage};
pub use error::{Error, Operation, Result};
pub use gateway::{
    Capabilities, CardToken, Completion, CurrencyFacts, Dispute, Gateway, IncomingRequest, Inquiry,
    OperationResult, OperationStatus, PaymentRef, ProviderMethod, RefundRequest, WebhookEvent,
    WebhookKind,
};
pub use manager::{Driver, Egypay, default_driver, driver};
pub use method::{BnplProvider, KioskNetwork, PaymentMethod, WalletProvider};
pub use migrations::migrations;
pub use money::{Currency, Money};
pub use payments::{Payments, StartedPayment};
pub use provider::EgypayServiceProvider;
pub use routes::routes;
pub use routing::{GatewayOption, Route, Selection, SkippedGateway};
pub use scope::{Owner, Scope};
pub use secret::Secret;
pub use status::PaymentStatus;
pub use store::{PaymentIntent, PaymentRefund, PaymentTransaction};

/// The current time: the application's clock (which tests can travel) inside the application,
/// the system clock outside it.
pub(crate) fn now() -> laravel::time::ZonedDateTime {
    if laravel::context::Context::current().is_some() {
        laravel::now()
    } else {
        laravel::time::Timestamp::now().to_zoned_datetime(laravel::time::tz::TimeZone::system())
    }
}

/// The README's examples, compiled as doctests (they use the `money` and `tenancy` features).
#[cfg(all(doctest, feature = "money", feature = "tenancy"))]
#[doc = include_str!("../README.md")]
pub struct ReadmeDoctests;
