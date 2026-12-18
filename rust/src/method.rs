//! Payment methods, the same names for every provider.

use std::fmt;

use serde::{Deserialize, Serialize};

/// A mobile wallet.
#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum WalletProvider {
    /// Vodafone Cash.
    VodafoneCash,
    /// Orange Cash.
    OrangeCash,
    /// e& money (Etisalat Cash).
    EtisalatCash,
    /// WE Pay.
    WePay,
    /// Any wallet the provider offers (the customer picks).
    Any,
}

/// A cash-collection network where the customer pays a reference code.
#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum KioskNetwork {
    /// Aman.
    Aman,
    /// Masary ("Basta").
    Masary,
    /// Any network the provider offers.
    Any,
}

/// A buy-now-pay-later provider.
#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum BnplProvider {
    /// valU.
    Valu,
    /// Souhoola.
    Souhoola,
    /// Shahry.
    Shahry,
    /// Sympl.
    Sympl,
    /// Halan.
    Halan,
    /// Contact / premium.
    Contact,
    /// Any BNPL the provider offers.
    Any,
}

/// How the customer pays.
///
/// Serialized as `{"type": "wallet", "provider": "vodafone_cash"}`. Use [`PaymentMethod::Other`]
/// for a provider-specific method this enum doesn't name; drivers pass its value through.
#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
#[non_exhaustive]
pub enum PaymentMethod {
    /// Debit/credit card (Visa, Mastercard, Amex; Meeza cards are cards).
    Card,
    /// Mobile wallet.
    Wallet {
        /// Which wallet.
        provider: WalletProvider,
    },
    /// A Fawry reference code paid at a Fawry outlet, app or ATM.
    FawryReference,
    /// A reference code paid at a kiosk network.
    Kiosk {
        /// Which network.
        network: KioskNetwork,
    },
    /// Buy now, pay later.
    Bnpl {
        /// Which provider.
        provider: BnplProvider,
    },
    /// Bank card installments.
    BankInstallments,
    /// Meeza (card or QR, where the provider treats it separately).
    Meeza,
    /// Apple Pay.
    ApplePay,
    /// InstaPay.
    InstaPay,
    /// The PayPal wallet (including Pay Later inside the PayPal page).
    #[serde(rename = "paypal")]
    PayPal,
    /// Google Pay.
    GooglePay,
    /// Stripe Link.
    Link,
    /// A provider-specific method, passed through as-is (for example a Paymob integration id).
    Other {
        /// The provider's identifier.
        value: String,
    },
}

impl PaymentMethod {
    /// valU.
    pub const VALU: Self = Self::Bnpl {
        provider: BnplProvider::Valu,
    };
    /// Vodafone Cash.
    pub const VODAFONE_CASH: Self = Self::Wallet {
        provider: WalletProvider::VodafoneCash,
    };
    /// Aman.
    pub const AMAN: Self = Self::Kiosk {
        network: KioskNetwork::Aman,
    };
    /// Masary.
    pub const MASARY: Self = Self::Kiosk {
        network: KioskNetwork::Masary,
    };

    /// A provider-specific method.
    #[must_use]
    pub fn other(value: impl Into<String>) -> Self {
        Self::Other {
            value: value.into(),
        }
    }

    /// A short name: `card`, `wallet`, `fawry_reference`, `kiosk`, `bnpl`, `bank_installments`,
    /// `meeza`, `apple_pay`, `instapay`, `paypal`, `google_pay`, `link`, `other`.
    #[must_use]
    pub const fn kind(&self) -> &'static str {
        match self {
            Self::Card => "card",
            Self::Wallet { .. } => "wallet",
            Self::FawryReference => "fawry_reference",
            Self::Kiosk { .. } => "kiosk",
            Self::Bnpl { .. } => "bnpl",
            Self::BankInstallments => "bank_installments",
            Self::Meeza => "meeza",
            Self::ApplePay => "apple_pay",
            Self::InstaPay => "instapay",
            Self::PayPal => "paypal",
            Self::GooglePay => "google_pay",
            Self::Link => "link",
            Self::Other { .. } => "other",
        }
    }

    /// Whether the customer pays offline with a reference code (no browser redirect).
    #[must_use]
    pub const fn is_reference_code(&self) -> bool {
        matches!(self, Self::FawryReference | Self::Kiosk { .. })
    }
}

impl fmt::Display for PaymentMethod {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Other { value } => write!(f, "other:{value}"),
            Self::Wallet { provider } => write!(
                f,
                "wallet:{}",
                serde_json::to_value(provider)
                    .ok()
                    .and_then(|v| v.as_str().map(str::to_owned))
                    .unwrap_or_default()
            ),
            Self::Kiosk { network } => write!(
                f,
                "kiosk:{}",
                serde_json::to_value(network)
                    .ok()
                    .and_then(|v| v.as_str().map(str::to_owned))
                    .unwrap_or_default()
            ),
            Self::Bnpl { provider } => write!(
                f,
                "bnpl:{}",
                serde_json::to_value(provider)
                    .ok()
                    .and_then(|v| v.as_str().map(str::to_owned))
                    .unwrap_or_default()
            ),
            other => f.write_str(other.kind()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn methods_serialize_with_a_type_tag() {
        assert_eq!(
            serde_json::to_value(PaymentMethod::VODAFONE_CASH).unwrap(),
            serde_json::json!({"type": "wallet", "provider": "vodafone_cash"})
        );
        assert_eq!(
            serde_json::to_value(PaymentMethod::Card).unwrap(),
            serde_json::json!({"type": "card"})
        );
        let parsed: PaymentMethod =
            serde_json::from_value(serde_json::json!({"type": "kiosk", "network": "aman"}))
                .unwrap();
        assert_eq!(parsed, PaymentMethod::AMAN);
        assert_eq!(PaymentMethod::VALU.to_string(), "bnpl:valu");
        assert_eq!(PaymentMethod::MASARY.to_string(), "kiosk:masary");
        assert_eq!(PaymentMethod::other("12345").to_string(), "other:12345");
        assert_eq!(PaymentMethod::ApplePay.to_string(), "apple_pay");
        assert!(PaymentMethod::FawryReference.is_reference_code());
        assert!(!PaymentMethod::Card.is_reference_code());
    }
}
