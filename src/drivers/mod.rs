//! The built-in drivers.
//!
//! | Driver | Provider |
//! | --- | --- |
//! | `paymob` | [`paymob::Paymob`]: Intention API, unified checkout |
//! | `paymob_legacy` | [`paymob::PaymobLegacy`]: iframe, wallet redirect, kiosk code |
//! | `fawry` | [`fawry::Fawry`] |
//! | `kashier` | [`kashier::Kashier`] |
//! | `geidea` | [`geidea::Geidea`] |
//! | `paysky` | [`paysky::PaySky`] |
//! | `opay` | [`opay::OPay`] |
//! | `fawaterak` | [`fawaterak::Fawaterak`] |
//! | `paytabs` | [`paytabs::PayTabs`] |
//! | `xpay` | [`xpay::XPay`]: Checkout Sessions |
//! | `myfatoorah` | [`myfatoorah::MyFatoorah`]: hosted payment page, webhook v2 |
//! | `stripe` | [`stripe::Stripe`]: Checkout Sessions (international) |
//! | `paypal` | [`paypal::PayPal`]: Orders v2 (international; the `paypal` feature) |
//! | `fake` | [`fake::FakeGateway`], for tests |

use std::sync::Arc;

use crate::gateway::{ConfigKeys, Gateway};

pub mod fake;
pub mod fawaterak;
pub mod fawry;
pub mod geidea;
pub mod kashier;
pub mod myfatoorah;
pub mod opay;
pub mod paymob;
#[cfg(feature = "paypal")]
pub mod paypal;
pub mod paysky;
pub mod paytabs;
pub mod stripe;
pub mod xpay;

/// The names of the built-in drivers.
pub const BUILT_IN: &[&str] = &[
    "paymob",
    "paymob_legacy",
    "fawry",
    "kashier",
    "geidea",
    "paysky",
    "opay",
    "fawaterak",
    "paytabs",
    "xpay",
    "myfatoorah",
    "stripe",
    #[cfg(feature = "paypal")]
    "paypal",
    "fake",
];

/// A fresh instance of every built-in driver.
#[must_use]
pub fn built_in() -> Vec<Arc<dyn Gateway>> {
    vec![
        Arc::new(paymob::Paymob),
        Arc::new(paymob::PaymobLegacy),
        Arc::new(fawry::Fawry),
        Arc::new(kashier::Kashier),
        Arc::new(geidea::Geidea),
        Arc::new(paysky::PaySky),
        Arc::new(opay::OPay),
        Arc::new(fawaterak::Fawaterak),
        Arc::new(paytabs::PayTabs),
        Arc::new(xpay::XPay),
        Arc::new(myfatoorah::MyFatoorah),
        Arc::new(stripe::Stripe),
        #[cfg(feature = "paypal")]
        Arc::new(paypal::PayPal),
        Arc::new(fake::FakeGateway::new()),
    ]
}

/// The config keys of a built-in driver (empty for unknown names).
#[must_use]
pub fn config_keys(driver: &str) -> ConfigKeys {
    built_in()
        .into_iter()
        .find(|gateway| gateway.name() == driver)
        .map(|gateway| gateway.config_keys())
        .unwrap_or_default()
}
