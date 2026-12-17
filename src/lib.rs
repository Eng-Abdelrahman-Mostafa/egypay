//! Egyptian payment gateways behind one interface, for [Laravel Rust](https://github.com/laravel/rust-framework).

#![forbid(unsafe_code)]
#![warn(missing_docs)]

pub mod checkout;
pub mod config;
pub mod credentials;
pub mod drivers;
pub mod error;
pub mod gateway;
pub mod http;
pub mod manager;
pub mod method;
pub mod money;
pub mod secret;
pub mod signature;
pub mod status;

pub use checkout::{Checkout, CheckoutAction, CheckoutRequest, Customer, Item, Language};
pub use config::{DriverConfig, EgypayConfig, Mode};
pub use error::{Error, Operation, Result};
pub use gateway::{
    Capabilities, Gateway, IncomingRequest, Inquiry, OperationResult, OperationStatus, PaymentRef,
    RefundRequest, WebhookEvent, WebhookKind,
};
pub use manager::{Driver, Egypay, default_driver, driver};
pub use method::{BnplProvider, KioskNetwork, PaymentMethod, WalletProvider};
pub use money::{Currency, Money};
pub use secret::Secret;
pub use status::PaymentStatus;

/// The current time: the application's clock (which tests can travel) inside the application,
/// the system clock outside it.
pub(crate) fn now() -> laravel::time::ZonedDateTime {
    if laravel::context::Context::current().is_some() {
        laravel::now()
    } else {
        laravel::time::Timestamp::now().to_zoned_datetime(laravel::time::tz::TimeZone::system())
    }
}
