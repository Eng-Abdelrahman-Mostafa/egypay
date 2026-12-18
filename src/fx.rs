//! Currency conversion: exact rates, one rounding, locked quotes and refund shares.
//!
//! A payment is priced in its **base** currency (the intent's amount) and may be charged in another
//! **presentment** currency (the attempt's amount). The conversion is exact rational arithmetic with
//! a single rounding at the end:
//!
//! ```text
//! exact  = base_minor × (rate / per) × 10^(exponent(to) − exponent(from)) × (10000 + markup_bps) / 10000
//! result = round(exact / step, rounding) × step
//! ```
//!
//! `rate / per` is the number of `to` units per `from` unit, kept as two decimal strings so a rate
//! like `1 USD = 48.25 EGP` (EGP → USD: `rate "1"`, `per "48.25"`) stays exact. `step` is the
//! gateway's granularity for that currency (1 unless the gateway documents otherwise). The result
//! must be at least one minor unit: a positive amount that converts to nothing is an error
//! (`amount_too_small`), never a free payment.
//!
//! Rates come from a [`RateSource`]: [`StaticRates`] (rates you set), or, with the `money` feature,
//! [`MoneyRates`] over any laravel-rust-moneyable rate provider.

use std::cmp::Ordering;
use std::collections::BTreeMap;
use std::fmt;
use std::str::FromStr;
use std::sync::Arc;

use serde::{Deserialize, Serialize};

use crate::error::{Error, Result};
use crate::money::{Currency, Money};

/// How the one rounding of a conversion rounds.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum Rounding {
    /// Nearest; ties away from zero (the default; PHP's `round()`).
    #[default]
    HalfUp,
    /// Nearest; ties toward zero.
    HalfDown,
    /// Nearest; ties to the even neighbour (banker's rounding).
    HalfEven,
    /// Away from zero.
    Up,
    /// Toward zero.
    Down,
    /// Toward positive infinity.
    Ceiling,
    /// Toward negative infinity.
    Floor,
    /// No rounding allowed: an inexact result is an error (`rounding_necessary`).
    Unnecessary,
}

impl Rounding {
    /// The wire name (`half_up`, …).
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::HalfUp => "half_up",
            Self::HalfDown => "half_down",
            Self::HalfEven => "half_even",
            Self::Up => "up",
            Self::Down => "down",
            Self::Ceiling => "ceiling",
            Self::Floor => "floor",
            Self::Unnecessary => "unnecessary",
        }
    }
}

impl FromStr for Rounding {
    type Err = Error;

    fn from_str(text: &str) -> Result<Self> {
        Ok(match text.trim() {
            "half_up" => Self::HalfUp,
            "half_down" => Self::HalfDown,
            "half_even" => Self::HalfEven,
            "up" => Self::Up,
            "down" => Self::Down,
            "ceiling" => Self::Ceiling,
            "floor" => Self::Floor,
            "unnecessary" => Self::Unnecessary,
            other => return Err(Error::Config(format!("unknown rounding mode `{other}`"))),
        })
    }
}

/// Why a conversion or a refund share could not be computed. The codes are shared with the PHP
/// and Go ports and the conformance vectors.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[non_exhaustive]
pub enum FxError {
    /// A positive amount converted to less than one minor unit.
    AmountTooSmall,
    /// `Rounding::Unnecessary` and the result is inexact.
    RoundingNecessary,
    /// A rate or `per` that isn't a positive decimal.
    InvalidRate,
    /// The rate's currencies don't match the conversion.
    CurrencyMismatch,
    /// The refund would exceed the base total.
    RefundExceedsPaid,
    /// No rate for the pair.
    RateNotFound,
    /// The numbers are too large to convert exactly.
    Overflow,
}

impl FxError {
    /// The wire code (`amount_too_small`, …).
    #[must_use]
    pub const fn code(self) -> &'static str {
        match self {
            Self::AmountTooSmall => "amount_too_small",
            Self::RoundingNecessary => "rounding_necessary",
            Self::InvalidRate => "invalid_rate",
            Self::CurrencyMismatch => "currency_mismatch",
            Self::RefundExceedsPaid => "refund_exceeds_paid",
            Self::RateNotFound => "rate_not_found",
            Self::Overflow => "overflow",
        }
    }
}

impl fmt::Display for FxError {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str(self.code())
    }
}

impl From<FxError> for Error {
    fn from(error: FxError) -> Self {
        Self::Fx {
            code: error.code().to_owned(),
        }
    }
}

/// An exact decimal: `mantissa × 10^-scale`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Decimal {
    mantissa: i128,
    scale: u32,
}

impl Decimal {
    fn parse(text: &str) -> Option<Self> {
        let text = text.trim();
        let (negative, digits) = match text.strip_prefix('-') {
            Some(rest) => (true, rest),
            None => (false, text),
        };
        let (whole, fraction) = digits.split_once('.').unwrap_or((digits, ""));
        if whole.is_empty() && fraction.is_empty() {
            return None;
        }
        if !whole
            .chars()
            .chain(fraction.chars())
            .all(|c| c.is_ascii_digit())
        {
            return None;
        }
        let scale = u32::try_from(fraction.len()).ok()?;
        let mut mantissa: i128 = 0;
        for digit in whole.chars().chain(fraction.chars()) {
            mantissa = mantissa
                .checked_mul(10)?
                .checked_add(i128::from(digit.to_digit(10)?))?;
        }
        Some(Self {
            mantissa: if negative { -mantissa } else { mantissa },
            scale,
        })
    }

    fn is_positive(self) -> bool {
        self.mantissa > 0
    }
}

/// An exchange rate: `rate / per` units of `to` per unit of `from`, as exact decimal strings.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct Rate {
    /// The currency converted from.
    pub from: Currency,
    /// The currency converted to.
    pub to: Currency,
    /// Units of `to`…
    pub rate: String,
    /// …per this many units of `from`.
    pub per: String,
    /// The day the rate applies to (`YYYY-MM-DD`), when the source says.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub on: Option<String>,
    /// Where it came from (`static`, a provider name).
    #[serde(default)]
    pub provider: String,
}

impl Rate {
    /// `rate` units of `to` per `per` units of `from`.
    ///
    /// # Errors
    ///
    /// `invalid_rate` when either isn't a positive decimal.
    pub fn new(
        from: Currency,
        to: Currency,
        rate: impl Into<String>,
        per: impl Into<String>,
    ) -> Result<Self> {
        let rate = Self {
            from,
            to,
            rate: rate.into(),
            per: per.into(),
            on: None,
            provider: "static".into(),
        };
        rate.ratio()?;
        Ok(rate)
    }

    /// The identity rate of a currency.
    #[must_use]
    pub fn identity(currency: &Currency) -> Self {
        Self {
            from: currency.clone(),
            to: currency.clone(),
            rate: "1".into(),
            per: "1".into(),
            on: None,
            provider: "identity".into(),
        }
    }

    /// The same rate, the other way round (exact: `rate` and `per` swap).
    #[must_use]
    pub fn inverse(&self) -> Self {
        Self {
            from: self.to.clone(),
            to: self.from.clone(),
            rate: self.per.clone(),
            per: self.rate.clone(),
            on: self.on.clone(),
            provider: self.provider.clone(),
        }
    }

    /// Set the provider name.
    #[must_use]
    pub fn provider(mut self, provider: impl Into<String>) -> Self {
        self.provider = provider.into();
        self
    }

    /// Set the day the rate applies to.
    #[must_use]
    pub fn on(mut self, day: impl Into<String>) -> Self {
        self.on = Some(day.into());
        self
    }

    /// `(numerator, denominator)` of `rate / per`, reduced.
    fn ratio(&self) -> std::result::Result<(i128, i128), FxError> {
        let rate = Decimal::parse(&self.rate).ok_or(FxError::InvalidRate)?;
        let per = Decimal::parse(&self.per).ok_or(FxError::InvalidRate)?;
        if !rate.is_positive() || !per.is_positive() {
            return Err(FxError::InvalidRate);
        }
        // rate.m / 10^rs ÷ (per.m / 10^ps) = rate.m × 10^ps / (per.m × 10^rs)
        let numerator = mul(rate.mantissa, pow10(per.scale)?)?;
        let denominator = mul(per.mantissa, pow10(rate.scale)?)?;
        Ok(reduce(numerator, denominator))
    }
}

fn pow10(exponent: u32) -> std::result::Result<i128, FxError> {
    10_i128.checked_pow(exponent).ok_or(FxError::Overflow)
}

fn mul(a: i128, b: i128) -> std::result::Result<i128, FxError> {
    a.checked_mul(b).ok_or(FxError::Overflow)
}

fn gcd(mut a: i128, mut b: i128) -> i128 {
    a = a.abs();
    b = b.abs();
    while b != 0 {
        (a, b) = (b, a % b);
    }
    a.max(1)
}

fn reduce(numerator: i128, denominator: i128) -> (i128, i128) {
    let divisor = gcd(numerator, denominator);
    let (mut n, mut d) = (numerator / divisor, denominator / divisor);
    if d < 0 {
        n = -n;
        d = -d;
    }
    (n, d)
}

/// Multiply two reduced fractions, reducing crosswise first to stay in range.
fn mul_frac(
    (an, ad): (i128, i128),
    (bn, bd): (i128, i128),
) -> std::result::Result<(i128, i128), FxError> {
    let g1 = gcd(an, bd);
    let g2 = gcd(bn, ad);
    let numerator = mul(an / g1, bn / g2)?;
    let denominator = mul(ad / g2, bd / g1)?;
    Ok(reduce(numerator, denominator))
}

/// Round `numerator / denominator` (denominator > 0) to an integer.
fn round(numerator: i128, denominator: i128, mode: Rounding) -> std::result::Result<i128, FxError> {
    let quotient = numerator.div_euclid(denominator); // floor
    let remainder = numerator.rem_euclid(denominator); // 0 ≤ r < d
    if remainder == 0 {
        return Ok(quotient);
    }
    let negative = numerator < 0;
    let ceiling = quotient + 1;
    let toward_zero = if negative { ceiling } else { quotient };
    let away = if negative { quotient } else { ceiling };
    // Compare the remainder with half the denominator.
    let half = (remainder * 2).cmp(&denominator);
    Ok(match mode {
        Rounding::Floor => quotient,
        Rounding::Ceiling => ceiling,
        Rounding::Down => toward_zero,
        Rounding::Up => away,
        Rounding::Unnecessary => return Err(FxError::RoundingNecessary),
        Rounding::HalfUp | Rounding::HalfDown | Rounding::HalfEven => match half {
            Ordering::Less => quotient,
            Ordering::Greater => ceiling,
            Ordering::Equal => match mode {
                Rounding::HalfUp => away,
                Rounding::HalfDown => toward_zero,
                _ => {
                    if quotient % 2 == 0 {
                        quotient
                    } else {
                        ceiling
                    }
                }
            },
        },
    })
}

/// Convert `base` with `rate` into `rate.to`, rounding once to a multiple of `step` (the gateway's
/// granularity, at least 1), with an optional markup in basis points applied before the rounding.
///
/// # Errors
///
/// [`FxError`]: `currency_mismatch` (the rate isn't from the base currency), `invalid_rate`,
/// `rounding_necessary`, `amount_too_small` (a positive amount that rounds to zero), `overflow`.
pub fn convert(
    base: &Money,
    rate: &Rate,
    rounding: Rounding,
    markup_bps: u32,
    step: i64,
) -> std::result::Result<Money, FxError> {
    if rate.from != base.currency {
        return Err(FxError::CurrencyMismatch);
    }
    let (rate_n, rate_d) = if rate.from == rate.to && rate.rate == rate.per {
        (1, 1)
    } else {
        rate.ratio()?
    };
    let shift = i64::from(rate.to.exponent()) - i64::from(base.currency.exponent());
    let scale = pow10(u32::try_from(shift.unsigned_abs()).map_err(|_| FxError::Overflow)?)?;
    let scale = if shift >= 0 { (scale, 1) } else { (1, scale) };
    let markup = reduce(10_000 + i128::from(markup_bps), 10_000);
    let step = i128::from(step.max(1));
    let mut exact = (i128::from(base.minor), 1);
    exact = mul_frac(exact, (rate_n, rate_d))?;
    exact = mul_frac(exact, scale)?;
    exact = mul_frac(exact, markup)?;
    exact = mul_frac(exact, (1, step))?;
    let units = round(exact.0, exact.1, rounding)?;
    let minor = mul(units, step)?;
    if base.minor > 0 && minor < 1 {
        return Err(FxError::AmountTooSmall);
    }
    let minor = i64::try_from(minor).map_err(|_| FxError::Overflow)?;
    Ok(Money::new(minor, rate.to.clone()))
}

/// Round an amount already in its currency to a multiple of `step` (half up). Used for surcharged
/// totals in a currency whose gateway takes only multiples of a step.
#[must_use]
pub fn round_to_step(amount: &Money, step: i64) -> Money {
    let step = step.max(1);
    if amount.minor % step == 0 {
        return amount.clone();
    }
    let units = round(i128::from(amount.minor), i128::from(step), Rounding::HalfUp)
        .unwrap_or(i128::from(amount.minor / step));
    let minor = i64::try_from(units * i128::from(step)).unwrap_or(amount.minor);
    Money::new(minor, amount.currency.clone())
}

/// The presentment share of a refund given in the base currency, rounded **cumulatively** so many
/// small refunds never exceed the presentment total and the refund that completes the base total
/// refunds exactly the remainder:
///
/// ```text
/// cumulative_after   = round_half_up((base_refunded_before + base_refund) × presentment_total / base_total)
/// presentment_refund = cumulative_after − presentment_refunded_before
/// ```
///
/// # Errors
///
/// `currency_mismatch` (the refund or the refunded amounts aren't in the quote's currencies),
/// `refund_exceeds_paid`, `overflow`.
pub fn refund_share(
    base_total: &Money,
    presentment_total: &Money,
    base_refund: &Money,
    base_refunded_before: &Money,
    presentment_refunded_before: &Money,
) -> std::result::Result<Money, FxError> {
    if base_refund.currency != base_total.currency
        || base_refunded_before.currency != base_total.currency
        || presentment_refunded_before.currency != presentment_total.currency
    {
        return Err(FxError::CurrencyMismatch);
    }
    let after = i128::from(base_refunded_before.minor) + i128::from(base_refund.minor);
    if base_refund.minor <= 0 || after > i128::from(base_total.minor) || base_total.minor <= 0 {
        return Err(FxError::RefundExceedsPaid);
    }
    let cumulative = round(
        mul(after, i128::from(presentment_total.minor))?,
        i128::from(base_total.minor),
        Rounding::HalfUp,
    )?;
    let share = cumulative - i128::from(presentment_refunded_before.minor);
    if share < 0 {
        return Err(FxError::RefundExceedsPaid);
    }
    let share = i64::try_from(share).map_err(|_| FxError::Overflow)?;
    Ok(Money::new(share, presentment_total.currency.clone()))
}

/// Where exchange rates come from.
///
/// `on` is the UTC day the quote is made (`YYYY-MM-DD`); a source returns its latest rate on or
/// before it. `None` means it has no rate for the pair.
#[async_trait::async_trait]
pub trait RateSource: Send + Sync {
    /// The rate from `from` to `to` for the day `on`.
    async fn rate(&self, from: &Currency, to: &Currency, on: &str) -> Result<Option<Rate>>;
}

/// Rates set in code or configuration. A pair is found directly or inverted exactly.
#[derive(Debug, Clone, Default)]
pub struct StaticRates {
    rates: Vec<Rate>,
}

impl StaticRates {
    /// No rates.
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Add a rate.
    #[must_use]
    pub fn with(mut self, rate: Rate) -> Self {
        self.rates.push(rate);
        self
    }

    /// Parse `EGYPAY_FX_RATES`-style text: `EGP:USD=1/48.25,EGP:SAR=1/13.10` (`from:to=rate/per`,
    /// `/per` optional).
    ///
    /// # Errors
    ///
    /// A malformed entry.
    pub fn parse(text: &str) -> Result<Self> {
        let mut rates = Self::new();
        for entry in text.split(',').map(str::trim).filter(|e| !e.is_empty()) {
            let malformed = || Error::Config(format!("malformed exchange rate `{entry}`"));
            let (pair, value) = entry.split_once('=').ok_or_else(malformed)?;
            let (from, to) = pair.split_once(':').ok_or_else(malformed)?;
            let (rate, per) = value.split_once('/').unwrap_or((value, "1"));
            rates = rates.with(Rate::new(
                Currency::new(from.trim())?,
                Currency::new(to.trim())?,
                rate.trim(),
                per.trim(),
            )?);
        }
        Ok(rates)
    }

    /// The rate for a pair, without I/O.
    #[must_use]
    pub fn find(&self, from: &Currency, to: &Currency) -> Option<Rate> {
        if from == to {
            return Some(Rate::identity(from));
        }
        self.rates
            .iter()
            .rev()
            .find(|rate| &rate.from == from && &rate.to == to)
            .cloned()
            .or_else(|| {
                self.rates
                    .iter()
                    .rev()
                    .find(|rate| &rate.from == to && &rate.to == from)
                    .map(Rate::inverse)
            })
    }

    /// Every rate.
    #[must_use]
    pub fn rates(&self) -> &[Rate] {
        &self.rates
    }
}

#[async_trait::async_trait]
impl RateSource for StaticRates {
    async fn rate(&self, from: &Currency, to: &Currency, _on: &str) -> Result<Option<Rate>> {
        Ok(self.find(from, to))
    }
}

/// A laravel-rust-moneyable rate provider as a [`RateSource`].
#[cfg(feature = "money")]
pub struct MoneyRates<P> {
    provider: P,
}

#[cfg(feature = "money")]
impl<P> MoneyRates<P> {
    /// Wrap a provider.
    pub fn new(provider: P) -> Self {
        Self { provider }
    }
}

#[cfg(feature = "money")]
#[async_trait::async_trait]
impl<P> RateSource for MoneyRates<P>
where
    P: laravel_money::fx::RateProvider + Send + Sync,
{
    async fn rate(&self, from: &Currency, to: &Currency, on: &str) -> Result<Option<Rate>> {
        if from == to {
            return Ok(Some(Rate::identity(from)));
        }
        let from_code: laravel_money::Currency = from
            .code()
            .parse()
            .map_err(|error| Error::Config(format!("currency `{from}`: {error}")))?;
        let to_code: laravel_money::Currency = to
            .code()
            .parse()
            .map_err(|error| Error::Config(format!("currency `{to}`: {error}")))?;
        let day = on.parse().ok();
        match self.provider.rate(from_code, to_code, day).await {
            Ok(rate) => Ok(Some(Rate {
                from: from.clone(),
                to: to.clone(),
                rate: rate.rate.to_string(),
                per: rate.per.to_string(),
                on: rate.on.map(|day| day.to_string()),
                provider: rate.provider.clone(),
            })),
            Err(laravel_money::MoneyError::RateNotFound { .. }) => Ok(None),
            Err(error) => Err(Error::Framework(format!(
                "exchange rate {from}→{to}: {error}"
            ))),
        }
    }
}

/// The registered rate source (none by default: only `currency: "base"` routes work then).
#[derive(Clone, Default)]
pub struct Rates {
    source: Option<Arc<dyn RateSource>>,
}

impl fmt::Debug for Rates {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("Rates")
            .field("configured", &self.source.is_some())
            .finish()
    }
}

impl Rates {
    /// Use `source`.
    #[must_use]
    pub fn new(source: impl RateSource + 'static) -> Self {
        Self {
            source: Some(Arc::new(source)),
        }
    }

    /// Whether a source is registered.
    #[must_use]
    pub fn is_available(&self) -> bool {
        self.source.is_some()
    }

    /// The rate for a pair (identity without a source when the currencies are equal).
    ///
    /// # Errors
    ///
    /// The source's error.
    pub async fn rate(&self, from: &Currency, to: &Currency, on: &str) -> Result<Option<Rate>> {
        if from == to {
            return Ok(Some(Rate::identity(from)));
        }
        match &self.source {
            Some(source) => source.rate(from, to, on).await,
            None => Ok(None),
        }
    }
}

/// FX settings: rounding, markup, quote lifetime.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct FxSettings {
    /// The one rounding (`EGYPAY_FX_ROUNDING`, default `half_up`).
    pub rounding: Rounding,
    /// A spread in basis points added before the rounding (`EGYPAY_FX_MARKUP_BPS`, default 0). A
    /// route rule's `markup_bps` replaces it for the candidates it routes.
    pub markup_bps: u32,
    /// How long a quote's rate is locked, in seconds (`EGYPAY_FX_QUOTE_TTL`, default 1800).
    pub quote_ttl_seconds: i64,
}

impl Default for FxSettings {
    fn default() -> Self {
        Self {
            rounding: Rounding::HalfUp,
            markup_bps: 0,
            quote_ttl_seconds: 30 * 60,
        }
    }
}

/// A table of rates by `(from, to)`, as used by an evaluation.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct RateTable {
    rates: BTreeMap<(Currency, Currency), Rate>,
}

impl RateTable {
    /// Add a rate.
    pub fn insert(&mut self, rate: Rate) {
        self.rates
            .insert((rate.from.clone(), rate.to.clone()), rate);
    }

    /// The rate for a pair: direct, inverted, or the identity.
    #[must_use]
    pub fn find(&self, from: &Currency, to: &Currency) -> Option<Rate> {
        if from == to {
            return Some(Rate::identity(from));
        }
        self.rates
            .get(&(from.clone(), to.clone()))
            .cloned()
            .or_else(|| {
                self.rates
                    .get(&(to.clone(), from.clone()))
                    .map(Rate::inverse)
            })
    }

    /// Whether there are no rates.
    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.rates.is_empty()
    }
}

impl FromIterator<Rate> for RateTable {
    fn from_iter<T: IntoIterator<Item = Rate>>(iter: T) -> Self {
        let mut table = Self::default();
        for rate in iter {
            table.insert(rate);
        }
        table
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn egp(minor: i64) -> Money {
        Money::egp(minor)
    }

    #[test]
    fn converts_with_one_rounding() {
        let rate = Rate::new(Currency::EGP, Currency::USD, "1", "48.25").unwrap();
        assert_eq!(
            convert(&egp(100_000), &rate, Rounding::HalfUp, 0, 1)
                .unwrap()
                .minor,
            2073
        );
        assert_eq!(
            convert(&egp(100_000), &rate, Rounding::Floor, 0, 1)
                .unwrap()
                .minor,
            2072
        );
        assert_eq!(
            convert(&egp(100_000), &rate, Rounding::HalfUp, 250, 1)
                .unwrap()
                .minor,
            2124
        );
        assert_eq!(
            convert(&egp(100_000), &rate, Rounding::Unnecessary, 0, 1),
            Err(FxError::RoundingNecessary)
        );
        let tie = Rate::new(Currency::EGP, Currency::USD, "1", "50").unwrap();
        assert_eq!(
            convert(&egp(25), &tie, Rounding::HalfUp, 0, 1)
                .unwrap()
                .minor,
            1
        );
        assert_eq!(
            convert(&egp(25), &tie, Rounding::HalfEven, 0, 1),
            Err(FxError::AmountTooSmall)
        );
        assert_eq!(
            convert(&egp(75), &tie, Rounding::HalfEven, 0, 1)
                .unwrap()
                .minor,
            2
        );
    }

    #[test]
    fn refunds_round_cumulatively() {
        let base = egp(100_000);
        let usd = |minor| Money::new(minor, Currency::USD);
        let first = refund_share(&base, &usd(2073), &egp(50_000), &egp(0), &usd(0)).unwrap();
        assert_eq!(first.minor, 1037);
        let second =
            refund_share(&base, &usd(2073), &egp(50_000), &egp(50_000), &usd(1037)).unwrap();
        assert_eq!(second.minor, 1036);
    }

    #[test]
    fn static_rates_invert_exactly() {
        let rates = StaticRates::parse("USD:EGP=48.25").unwrap();
        let rate = rates.find(&Currency::EGP, &Currency::USD).unwrap();
        assert_eq!((rate.rate.as_str(), rate.per.as_str()), ("1", "48.25"));
    }
}
