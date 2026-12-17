//! Fee rules: the gateway's cost and your commission per transaction, the surcharge a customer
//! pays for choosing a gateway or method, and the net settlement, grouped per currency (amounts
//! in different currencies are never added together).
//!
//! Set the schedule on the manager ([`Egypay::set_fees`](crate::Egypay::set_fees)) and the
//! picker ([`Payments::options`](crate::Payments::options)) shows each option's surcharge and
//! fees; [`Payments::execute`](crate::Payments::execute) adds the surcharge to the attempt.
//!
//! ```
//! use egypay::fees::{FeeRule, FeeSchedule};
//! use egypay::Money;
//!
//! let schedule = FeeSchedule::new()
//!     // Paymob cards: 2.75% + 3 EGP.
//!     .gateway(FeeRule::percent_bps(275).plus_fixed(3_00).provider("paymob").method("card"))
//!     // Fawry: 1.5%, at least 2.5 EGP, at most 15 EGP.
//!     .gateway(FeeRule::percent_bps(150).min(2_50).max(15_00).provider("fawry"))
//!     // Platform commission: 5% of everything.
//!     .commission(FeeRule::percent_bps(500));
//!
//! let fees = schedule.quote("paymob", &Money::egp(1_000_00), Some("card"), false);
//! assert_eq!(fees.gateway_cost.minor, 30_50);
//! assert_eq!(fees.commission.minor, 50_00);
//! assert_eq!(fees.net.minor, 919_50);
//! ```

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

use crate::money::{Currency, Money};

/// A fee: a percentage in basis points (1/100 of a percent) plus a fixed amount in minor units,
/// clamped to a minimum and maximum, applying to the transactions its filters match.
#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
#[non_exhaustive]
pub struct FeeRule {
    /// Percentage in basis points (`275` = 2.75%).
    pub bps: u32,
    /// Fixed part in minor units of the transaction's currency.
    pub fixed_minor: i64,
    /// Minimum fee in minor units.
    pub min_minor: Option<i64>,
    /// Maximum fee in minor units.
    pub max_minor: Option<i64>,
    /// Only this provider (driver config name).
    pub provider: Option<String>,
    /// Only this currency (ISO code).
    pub currency: Option<String>,
    /// Only this method kind ([`PaymentMethod::kind`](crate::PaymentMethod::kind): `card`,
    /// `wallet`, `kiosk`, …).
    pub method: Option<String>,
    /// A name for reports (`"card processing"`, `"platform commission"`).
    #[serde(default)]
    pub name: Option<String>,
}

impl FeeRule {
    /// A percentage fee in basis points.
    #[must_use]
    pub fn percent_bps(bps: u32) -> Self {
        Self {
            bps,
            ..Self::default()
        }
    }

    /// A fixed fee in minor units.
    #[must_use]
    pub fn fixed(minor: i64) -> Self {
        Self {
            fixed_minor: minor,
            ..Self::default()
        }
    }

    /// Add a fixed part.
    #[must_use]
    pub const fn plus_fixed(mut self, minor: i64) -> Self {
        self.fixed_minor = minor;
        self
    }

    /// Clamp to at least `minor`.
    #[must_use]
    pub const fn min(mut self, minor: i64) -> Self {
        self.min_minor = Some(minor);
        self
    }

    /// Clamp to at most `minor`.
    #[must_use]
    pub const fn max(mut self, minor: i64) -> Self {
        self.max_minor = Some(minor);
        self
    }

    /// Only for `provider`.
    #[must_use]
    pub fn provider(mut self, provider: impl Into<String>) -> Self {
        self.provider = Some(provider.into());
        self
    }

    /// Only for `currency`.
    #[must_use]
    pub fn currency(mut self, currency: impl Into<String>) -> Self {
        self.currency = Some(currency.into().to_ascii_uppercase());
        self
    }

    /// Only for a method kind.
    #[must_use]
    pub fn method(mut self, method: impl Into<String>) -> Self {
        self.method = Some(method.into());
        self
    }

    /// Name the rule.
    #[must_use]
    pub fn named(mut self, name: impl Into<String>) -> Self {
        self.name = Some(name.into());
        self
    }

    /// Whether the rule applies.
    #[must_use]
    pub fn matches(&self, provider: &str, currency: &Currency, method: Option<&str>) -> bool {
        self.provider.as_deref().is_none_or(|p| p == provider)
            && self
                .currency
                .as_deref()
                .is_none_or(|c| c.eq_ignore_ascii_case(currency.code()))
            && self.method.as_deref().is_none_or(|m| method == Some(m))
    }

    /// How specific the rule is (more filters win).
    fn specificity(&self) -> u8 {
        u8::from(self.provider.is_some())
            + u8::from(self.currency.is_some())
            + u8::from(self.method.is_some())
    }

    /// The fee on `amount`, rounded half up to the minor unit, never more than the amount.
    #[must_use]
    pub fn fee(&self, amount: &Money) -> Money {
        let gross = i128::from(amount.minor.max(0));
        let percent = (gross * i128::from(self.bps) + 5_000) / 10_000;
        let mut fee = percent + i128::from(self.fixed_minor);
        if let Some(min) = self.min_minor {
            fee = fee.max(i128::from(min));
        }
        if let Some(max) = self.max_minor {
            fee = fee.min(i128::from(max));
        }
        let fee = fee.clamp(0, gross);
        Money::new(
            i64::try_from(fee).unwrap_or(i64::MAX),
            amount.currency.clone(),
        )
    }
}

/// The fees on one transaction.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct FeeBreakdown {
    /// What the customer paid.
    pub gross: Money,
    /// What the gateway keeps.
    pub gateway_cost: Money,
    /// Your commission.
    pub commission: Money,
    /// What is left: gross − gateway cost − commission (never below zero).
    pub net: Money,
    /// The names of the rules that applied (gateway cost first).
    #[serde(default)]
    pub rules: Vec<String>,
}

/// Gateway-cost rules and commission rules. For each, the most specific matching rule applies
/// (ties: the first added).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct FeeSchedule {
    /// Gateway cost rules.
    pub gateway: Vec<FeeRule>,
    /// Commission rules.
    pub commission: Vec<FeeRule>,
    /// Customer surcharge rules: added to what the customer pays for a gateway or method.
    #[serde(default)]
    pub surcharge: Vec<FeeRule>,
}

fn best<'a>(
    rules: &'a [FeeRule],
    provider: &str,
    currency: &Currency,
    method: Option<&str>,
) -> Option<&'a FeeRule> {
    let mut best: Option<&FeeRule> = None;
    for rule in rules
        .iter()
        .filter(|rule| rule.matches(provider, currency, method))
    {
        if best.is_none_or(|current| rule.specificity() > current.specificity()) {
            best = Some(rule);
        }
    }
    best
}

impl FeeSchedule {
    /// An empty schedule (no fees).
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Add a gateway-cost rule.
    #[must_use]
    pub fn gateway(mut self, rule: FeeRule) -> Self {
        self.gateway.push(rule);
        self
    }

    /// Add a commission rule.
    #[must_use]
    pub fn commission(mut self, rule: FeeRule) -> Self {
        self.commission.push(rule);
        self
    }

    /// Add a customer surcharge rule.
    #[must_use]
    pub fn surcharge(mut self, rule: FeeRule) -> Self {
        self.surcharge.push(rule);
        self
    }

    /// The surcharge for paying `amount` through `provider` with `method` (zero when no rule
    /// matches).
    #[must_use]
    pub fn surcharge_for(&self, provider: &str, amount: &Money, method: Option<&str>) -> Money {
        best(&self.surcharge, provider, &amount.currency, method).map_or_else(
            || Money::new(0, amount.currency.clone()),
            |rule| {
                // A surcharge isn't capped by the amount: it is added to it.
                let gross = i128::from(amount.minor.max(0));
                let percent = (gross * i128::from(rule.bps) + 5_000) / 10_000;
                let mut fee = percent + i128::from(rule.fixed_minor);
                if let Some(min) = rule.min_minor {
                    fee = fee.max(i128::from(min));
                }
                if let Some(max) = rule.max_minor {
                    fee = fee.min(i128::from(max));
                }
                Money::new(
                    i64::try_from(fee.max(0)).unwrap_or(i64::MAX),
                    amount.currency.clone(),
                )
            },
        )
    }

    /// The fees on `amount` paid through `provider` with `method`. A transaction paid from the
    /// customer's balance (no gateway involved) is free of both.
    #[must_use]
    pub fn quote(
        &self,
        provider: &str,
        amount: &Money,
        method: Option<&str>,
        paid_from_balance: bool,
    ) -> FeeBreakdown {
        let zero = Money::new(0, amount.currency.clone());
        let mut rules = Vec::new();
        let (gateway_cost, commission) = if paid_from_balance {
            (zero.clone(), zero)
        } else {
            let gateway_rule = best(&self.gateway, provider, &amount.currency, method);
            let commission_rule = best(&self.commission, provider, &amount.currency, method);
            for rule in [gateway_rule, commission_rule].into_iter().flatten() {
                if let Some(name) = &rule.name {
                    rules.push(name.clone());
                }
            }
            let gateway = gateway_rule.map_or_else(|| zero.clone(), |rule| rule.fee(amount));
            let commission = commission_rule.map_or(zero, |rule| rule.fee(amount));
            (gateway, commission)
        };
        let net = (amount.minor - gateway_cost.minor - commission.minor).max(0);
        FeeBreakdown {
            gross: amount.clone(),
            net: Money::new(net, amount.currency.clone()),
            gateway_cost,
            commission,
            rules,
        }
    }

    /// The fees on a stored payment (its paid amount minus refunds; nothing for unpaid ones).
    #[must_use]
    pub fn quote_payment(
        &self,
        payment: &crate::store::PaymentTransaction,
        paid_from_balance: bool,
    ) -> FeeBreakdown {
        let collected = if payment.status.is_paid() {
            payment.refundable()
        } else {
            Money::new(0, payment.amount.currency.clone())
        };
        let method = payment.method.as_ref().map(crate::PaymentMethod::kind);
        self.quote(&payment.provider, &collected, method, paid_from_balance)
    }

    /// Totals per currency code.
    #[must_use]
    pub fn summarize<'a>(
        &self,
        breakdowns: impl IntoIterator<Item = &'a FeeBreakdown>,
    ) -> BTreeMap<String, FeeTotals> {
        let mut totals: BTreeMap<String, FeeTotals> = BTreeMap::new();
        for breakdown in breakdowns {
            let entry = totals
                .entry(breakdown.gross.currency.code().to_owned())
                .or_insert_with(|| FeeTotals::zero(&breakdown.gross.currency));
            entry.count += 1;
            entry.gross.minor += breakdown.gross.minor;
            entry.gateway_cost.minor += breakdown.gateway_cost.minor;
            entry.commission.minor += breakdown.commission.minor;
            entry.net.minor += breakdown.net.minor;
        }
        totals
    }
}

/// Totals for one currency.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct FeeTotals {
    /// Transactions counted.
    pub count: u64,
    /// Total gross.
    pub gross: Money,
    /// Total gateway cost.
    pub gateway_cost: Money,
    /// Total commission.
    pub commission: Money,
    /// Total net settlement.
    pub net: Money,
}

impl FeeTotals {
    fn zero(currency: &Currency) -> Self {
        let zero = Money::new(0, currency.clone());
        Self {
            count: 0,
            gross: zero.clone(),
            gateway_cost: zero.clone(),
            commission: zero.clone(),
            net: zero,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn usd(minor: i64) -> Money {
        Money::new(minor, Currency::new("USD").unwrap())
    }

    #[test]
    fn percent_fixed_min_max_and_rounding() {
        assert_eq!(
            FeeRule::percent_bps(275).fee(&Money::egp(100_00)).minor,
            2_75
        );
        // 2.75% of 0.33 = 0.009075 → rounds to 0.01.
        assert_eq!(FeeRule::percent_bps(275).fee(&Money::egp(33)).minor, 1);
        assert_eq!(
            FeeRule::percent_bps(150)
                .min(2_50)
                .fee(&Money::egp(10_00))
                .minor,
            2_50
        );
        assert_eq!(
            FeeRule::percent_bps(150)
                .max(15_00)
                .fee(&Money::egp(5_000_00))
                .minor,
            15_00
        );
        assert_eq!(
            FeeRule::fixed(3_00).fee(&Money::egp(1_00)).minor,
            1_00,
            "never above the amount"
        );
    }

    #[test]
    fn most_specific_rule_wins_and_filters_apply() {
        let schedule = FeeSchedule::new()
            .gateway(FeeRule::percent_bps(300))
            .gateway(FeeRule::percent_bps(200).provider("paymob"))
            .gateway(
                FeeRule::percent_bps(100)
                    .provider("paymob")
                    .method("wallet"),
            )
            .gateway(FeeRule::percent_bps(50).currency("usd"));
        assert_eq!(
            schedule
                .quote("paymob", &Money::egp(100_00), Some("card"), false)
                .gateway_cost
                .minor,
            2_00
        );
        assert_eq!(
            schedule
                .quote("paymob", &Money::egp(100_00), Some("wallet"), false)
                .gateway_cost
                .minor,
            1_00
        );
        assert_eq!(
            schedule
                .quote("fawry", &Money::egp(100_00), None, false)
                .gateway_cost
                .minor,
            3_00
        );
        assert_eq!(
            schedule
                .quote("fawry", &usd(100_00), None, false)
                .gateway_cost
                .minor,
            50
        );
    }

    #[test]
    fn balance_payments_are_free_and_totals_stay_per_currency() {
        let schedule = FeeSchedule::new()
            .gateway(FeeRule::percent_bps(1_000))
            .commission(FeeRule::fixed(1_00));
        let free = schedule.quote("paymob", &Money::egp(50_00), None, true);
        assert_eq!(
            (
                free.gateway_cost.minor,
                free.commission.minor,
                free.net.minor
            ),
            (0, 0, 50_00)
        );

        let egp = schedule.quote("paymob", &Money::egp(100_00), None, false);
        let usd = schedule.quote("paytabs", &usd(10_00), None, false);
        let totals = schedule.summarize([&egp, &usd, &free]);
        assert_eq!(totals.len(), 2);
        assert_eq!(totals["EGP"].count, 2);
        assert_eq!(totals["EGP"].gross.minor, 150_00);
        assert_eq!(totals["EGP"].gateway_cost.minor, 10_00);
        assert_eq!(totals["EGP"].commission.minor, 1_00);
        assert_eq!(totals["EGP"].net.minor, 139_00);
        assert_eq!(totals["USD"].net.minor, 8_00);
    }
}
