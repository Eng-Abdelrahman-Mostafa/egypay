//! The built-in drivers.
//!
//! | Driver | Provider |
//! | --- | --- |
//! | `paymob` | [`paymob::Paymob`]: Intention API, unified checkout |
//! | `paymob_legacy` | [`paymob::PaymobLegacy`]: iframe, wallet redirect, kiosk code |
//! | `fawry` | [`fawry::Fawry`] |
//! | `kashier` | [`kashier::Kashier`] |
//! | `fake` | [`fake::FakeGateway`], for tests |

use std::sync::Arc;

use crate::gateway::{ConfigKeys, Gateway};

pub mod fake;
pub mod fawry;
pub mod kashier;
pub mod paymob;

/// The names of the built-in drivers.
pub const BUILT_IN: &[&str] = &["paymob", "paymob_legacy", "fawry", "kashier", "fake"];

/// A fresh instance of every built-in driver.
#[must_use]
pub fn built_in() -> Vec<Arc<dyn Gateway>> {
    vec![
        Arc::new(paymob::Paymob),
        Arc::new(paymob::PaymobLegacy),
        Arc::new(fawry::Fawry),
        Arc::new(kashier::Kashier),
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
