//! Amounts in integer minor units with an ISO 4217 currency.
//!
//! Gateways disagree on units: Paymob, OPay, PaySky and XPay take piasters, Fawry, Geidea, Kashier,
//! Fawaterak and PayTabs take a decimal string in pounds. A [`Money`] always holds minor units, and
//! each driver converts to its wire format with [`Money::to_decimal_string`] or
//! [`Money::minor`]. Floats never appear.

use std::fmt;
use std::str::FromStr;

use serde::{Deserialize, Serialize};

use crate::error::{Error, Result};

/// An ISO 4217 currency code, upper case, with its number of minor-unit digits.
#[derive(Debug, Clone, PartialEq, Eq, Hash, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(try_from = "String", into = "String")]
pub struct Currency {
    code: [u8; 3],
}

impl Currency {
    /// Egyptian pound.
    pub const EGP: Self = Self { code: *b"EGP" };
    /// US dollar.
    pub const USD: Self = Self { code: *b"USD" };
    /// Euro.
    pub const EUR: Self = Self { code: *b"EUR" };
    /// Saudi riyal.
    pub const SAR: Self = Self { code: *b"SAR" };
    /// UAE dirham.
    pub const AED: Self = Self { code: *b"AED" };
    /// Kuwaiti dinar (3 decimals).
    pub const KWD: Self = Self { code: *b"KWD" };

    /// Parse a three-letter code (any case).
    ///
    /// # Errors
    ///
    /// [`Error::InvalidRequest`] when the code isn't three ASCII letters.
    pub fn new(code: &str) -> Result<Self> {
        let bytes = code.trim().as_bytes();
        if bytes.len() != 3 || !bytes.iter().all(u8::is_ascii_alphabetic) {
            return Err(Error::InvalidRequest(format!(
                "`{code}` is not an ISO 4217 currency code"
            )));
        }
        let mut upper = [0u8; 3];
        for (slot, byte) in upper.iter_mut().zip(bytes) {
            *slot = byte.to_ascii_uppercase();
        }
        Ok(Self { code: upper })
    }

    /// The code, such as `"EGP"`.
    #[must_use]
    pub fn code(&self) -> &str {
        // Always three ASCII letters (checked in `new`).
        std::str::from_utf8(&self.code).unwrap_or("XXX")
    }

    /// Digits after the decimal point: 3 for the dinars and rials that use fils/baisa, 0 for
    /// currencies without minor units, 2 otherwise.
    #[must_use]
    pub fn exponent(&self) -> u32 {
        match self.code() {
            "BHD" | "IQD" | "JOD" | "KWD" | "LYD" | "OMR" | "TND" => 3,
            "BIF" | "CLP" | "DJF" | "GNF" | "ISK" | "JPY" | "KMF" | "KRW" | "PYG" | "RWF"
            | "UGX" | "VND" | "VUV" | "XAF" | "XOF" | "XPF" => 0,
            _ => 2,
        }
    }

    /// The ISO 4217 numeric code for the currencies Egyptian gateways use (PaySky and some
    /// acquirers send `818` for EGP).
    #[must_use]
    pub fn numeric(&self) -> Option<u16> {
        Some(match self.code() {
            "EGP" => 818,
            "USD" => 840,
            "EUR" => 978,
            "GBP" => 826,
            "SAR" => 682,
            "AED" => 784,
            "KWD" => 414,
            "QAR" => 634,
            "OMR" => 512,
            "BHD" => 48,
            "JOD" => 400,
            _ => return None,
        })
    }

    /// The currency for an ISO 4217 numeric code (see [`numeric`](Self::numeric)).
    #[must_use]
    pub fn from_numeric(numeric: u16) -> Option<Self> {
        let code = match numeric {
            818 => "EGP",
            840 => "USD",
            978 => "EUR",
            826 => "GBP",
            682 => "SAR",
            784 => "AED",
            414 => "KWD",
            634 => "QAR",
            512 => "OMR",
            48 => "BHD",
            400 => "JOD",
            _ => return None,
        };
        Self::new(code).ok()
    }
}

impl fmt::Display for Currency {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.code())
    }
}

impl FromStr for Currency {
    type Err = Error;

    fn from_str(code: &str) -> Result<Self> {
        Self::new(code)
    }
}

impl TryFrom<String> for Currency {
    type Error = Error;

    fn try_from(code: String) -> Result<Self> {
        Self::new(&code)
    }
}

impl From<Currency> for String {
    fn from(currency: Currency) -> Self {
        currency.code().to_owned()
    }
}

/// An amount of money: integer minor units (piasters for EGP) and a currency.
#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub struct Money {
    /// Minor units, such as piasters. Never negative for payments and refunds.
    pub minor: i64,
    /// The currency.
    pub currency: Currency,
}

impl Money {
    /// An amount in minor units: `Money::new(15_050, Currency::EGP)` is 150.50 EGP.
    #[must_use]
    pub const fn new(minor: i64, currency: Currency) -> Self {
        Self { minor, currency }
    }

    /// EGP in piasters.
    #[must_use]
    pub const fn egp(piasters: i64) -> Self {
        Self::new(piasters, Currency::EGP)
    }

    /// Parse a decimal amount in major units (`"150.5"`, `"150.50"`, `"150"`), as gateways send
    /// them. More digits than the currency allows are rejected rather than rounded.
    ///
    /// # Errors
    ///
    /// [`Error::InvalidRequest`] for anything that isn't a plain decimal number.
    pub fn from_decimal(amount: &str, currency: Currency) -> Result<Self> {
        let invalid = || {
            Error::InvalidRequest(format!(
                "`{amount}` is not a valid {currency} amount",
                currency = currency.code()
            ))
        };
        let text = amount.trim();
        let (negative, digits) = match text.strip_prefix('-') {
            Some(rest) => (true, rest),
            None => (false, text),
        };
        let (whole, fraction) = digits.split_once('.').unwrap_or((digits, ""));
        if whole.is_empty() && fraction.is_empty()
            || !whole.bytes().all(|b| b.is_ascii_digit())
            || !fraction.bytes().all(|b| b.is_ascii_digit())
        {
            return Err(invalid());
        }
        let exponent = currency.exponent() as usize;
        let trimmed = fraction.trim_end_matches('0');
        if trimmed.len() > exponent {
            return Err(invalid());
        }
        let mut padded = trimmed.to_owned();
        while padded.len() < exponent {
            padded.push('0');
        }
        let whole: i64 = if whole.is_empty() {
            0
        } else {
            whole.parse().map_err(|_| invalid())?
        };
        let fraction: i64 = if padded.is_empty() {
            0
        } else {
            padded.parse().map_err(|_| invalid())?
        };
        let minor = whole
            .checked_mul(10_i64.pow(currency.exponent()))
            .and_then(|value| value.checked_add(fraction))
            .ok_or_else(invalid)?;
        Ok(Self::new(if negative { -minor } else { minor }, currency))
    }

    /// Parse a JSON number or string in major units (`150.5` or `"150.50"`).
    ///
    /// # Errors
    ///
    /// As [`from_decimal`](Self::from_decimal).
    pub fn from_json_major(value: &serde_json::Value, currency: Currency) -> Result<Self> {
        match value {
            serde_json::Value::String(text) => Self::from_decimal(text, currency),
            serde_json::Value::Number(number) => Self::from_decimal(&number.to_string(), currency),
            other => Err(Error::InvalidRequest(format!("`{other}` is not an amount"))),
        }
    }

    /// The amount in major units with exactly the currency's digits: `"150.50"`.
    #[must_use]
    pub fn to_decimal_string(&self) -> String {
        let exponent = self.currency.exponent();
        let sign = if self.minor < 0 { "-" } else { "" };
        let absolute = self.minor.unsigned_abs();
        if exponent == 0 {
            return format!("{sign}{absolute}");
        }
        let scale = 10_u64.pow(exponent);
        format!(
            "{sign}{}.{:0width$}",
            absolute / scale,
            absolute % scale,
            width = exponent as usize
        )
    }

    /// Whether the amount is zero.
    #[must_use]
    pub const fn is_zero(&self) -> bool {
        self.minor == 0
    }

    /// `self + other` in the same currency.
    ///
    /// # Errors
    ///
    /// [`Error::InvalidRequest`] for different currencies or overflow.
    pub fn checked_add(&self, other: &Self) -> Result<Self> {
        self.same_currency(other)?;
        self.minor
            .checked_add(other.minor)
            .map(|minor| Self::new(minor, self.currency.clone()))
            .ok_or_else(|| Error::InvalidRequest("amount overflow".into()))
    }

    /// `self - other` in the same currency.
    ///
    /// # Errors
    ///
    /// [`Error::InvalidRequest`] for different currencies or overflow.
    pub fn checked_sub(&self, other: &Self) -> Result<Self> {
        self.same_currency(other)?;
        self.minor
            .checked_sub(other.minor)
            .map(|minor| Self::new(minor, self.currency.clone()))
            .ok_or_else(|| Error::InvalidRequest("amount overflow".into()))
    }

    fn same_currency(&self, other: &Self) -> Result<()> {
        if self.currency == other.currency {
            Ok(())
        } else {
            Err(Error::InvalidRequest(format!(
                "cannot combine {} with {}",
                self.currency, other.currency
            )))
        }
    }
}

impl fmt::Display for Money {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{} {}", self.to_decimal_string(), self.currency)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decimal_round_trip_respects_the_exponent() {
        assert_eq!(Money::egp(15_050).to_decimal_string(), "150.50");
        assert_eq!(Money::egp(5).to_decimal_string(), "0.05");
        assert_eq!(
            Money::new(1_234, Currency::KWD).to_decimal_string(),
            "1.234"
        );
        assert_eq!(
            Money::new(500, Currency::new("JPY").unwrap()).to_decimal_string(),
            "500"
        );
        assert_eq!(Money::egp(-150).to_decimal_string(), "-1.50");
        assert_eq!(
            Money::from_decimal("150.5", Currency::EGP).unwrap(),
            Money::egp(15_050)
        );
        assert_eq!(
            Money::from_decimal("150.500", Currency::EGP).unwrap(),
            Money::egp(15_050)
        );
        assert_eq!(
            Money::from_decimal("150", Currency::EGP).unwrap(),
            Money::egp(15_000)
        );
        assert_eq!(
            Money::from_decimal(".5", Currency::EGP).unwrap(),
            Money::egp(50)
        );
    }

    #[test]
    fn decimals_beyond_the_exponent_and_garbage_are_rejected() {
        assert!(Money::from_decimal("1.005", Currency::EGP).is_err());
        assert!(Money::from_decimal("1e3", Currency::EGP).is_err());
        assert!(Money::from_decimal("", Currency::EGP).is_err());
        assert!(Money::from_decimal("12,50", Currency::EGP).is_err());
        assert!(Money::from_decimal("99999999999999999999", Currency::EGP).is_err());
    }

    #[test]
    fn json_numbers_and_strings_parse() {
        assert_eq!(
            Money::from_json_major(&serde_json::json!(20.5), Currency::EGP).unwrap(),
            Money::egp(2_050)
        );
        assert_eq!(
            Money::from_json_major(&serde_json::json!("20.00"), Currency::EGP).unwrap(),
            Money::egp(2_000)
        );
        assert!(Money::from_json_major(&serde_json::json!(null), Currency::EGP).is_err());
    }

    #[test]
    fn currencies_validate_and_map_numeric_codes() {
        assert_eq!(Currency::new("egp").unwrap(), Currency::EGP);
        assert!(Currency::new("EG").is_err());
        assert!(Currency::new("E1P").is_err());
        assert_eq!(Currency::EGP.numeric(), Some(818));
        assert_eq!(Currency::from_numeric(818), Some(Currency::EGP));
        assert_eq!(
            serde_json::to_string(&Money::egp(100)).unwrap(),
            r#"{"minor":100,"currency":"EGP"}"#
        );
        assert!(serde_json::from_str::<Currency>(r#""EGPX""#).is_err());
    }

    #[test]
    fn arithmetic_refuses_mixed_currencies() {
        let egp = Money::egp(100);
        assert_eq!(egp.checked_add(&Money::egp(50)).unwrap(), Money::egp(150));
        assert_eq!(egp.checked_sub(&Money::egp(150)).unwrap(), Money::egp(-50));
        assert!(egp.checked_add(&Money::new(1, Currency::USD)).is_err());
    }
}

#[cfg(feature = "money")]
mod interop {
    //! Conversions to and from `laravel-rust-moneyable` (the `money` feature).

    use super::{Currency, Money};
    use crate::error::{Error, Result};

    impl TryFrom<Currency> for laravel_money::Currency {
        type Error = Error;

        fn try_from(currency: Currency) -> Result<Self> {
            let converted = currency
                .code()
                .parse::<laravel_money::Currency>()
                .map_err(|error| Error::InvalidRequest(error.to_string()))?;
            let minor_per_major = 10_i64.pow(currency.exponent());
            if converted.minor_per_major() != minor_per_major {
                return Err(Error::InvalidRequest(format!(
                    "{} has different minor units in laravel-rust-moneyable",
                    currency.code()
                )));
            }
            Ok(converted)
        }
    }

    impl TryFrom<laravel_money::Currency> for Currency {
        type Error = Error;

        fn try_from(currency: laravel_money::Currency) -> Result<Self> {
            let converted = Currency::new(currency.code())?;
            if 10_i64.pow(converted.exponent()) != currency.minor_per_major() {
                return Err(Error::InvalidRequest(format!(
                    "{} has different minor units in egypay",
                    currency.code()
                )));
            }
            Ok(converted)
        }
    }

    impl TryFrom<Money> for laravel_money::Money {
        type Error = Error;

        /// The same minor units in laravel-rust-moneyable's type.
        fn try_from(money: Money) -> Result<Self> {
            Ok(Self::from_minor(money.minor, money.currency.try_into()?))
        }
    }

    impl TryFrom<laravel_money::Money> for Money {
        type Error = Error;

        /// The same minor units in egypay's type.
        fn try_from(money: laravel_money::Money) -> Result<Self> {
            Ok(Self::new(money.minor(), money.currency.try_into()?))
        }
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        #[test]
        fn round_trips_minor_units() {
            let egp = Money::egp(150_25);
            let converted = laravel_money::Money::try_from(egp.clone()).unwrap();
            assert_eq!(converted.minor(), 150_25);
            assert_eq!(converted.currency.code(), "EGP");
            assert_eq!(Money::try_from(converted).unwrap(), egp);

            let kwd = Money::new(1_250, Currency::KWD);
            let converted = laravel_money::Money::try_from(kwd.clone()).unwrap();
            assert_eq!(converted.minor(), 1_250);
            assert_eq!(Money::try_from(converted).unwrap(), kwd);
        }
    }
}
