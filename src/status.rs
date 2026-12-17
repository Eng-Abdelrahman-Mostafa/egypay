//! The normalised payment status and its transition rules.

use std::fmt;
use std::str::FromStr;

use serde::{Deserialize, Serialize};

use crate::error::Error;

/// Where a payment stands, the same for every provider. The provider's own status is kept next to
/// it as `raw_status`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum PaymentStatus {
    /// Created; the customer hasn't paid yet (includes an unpaid Fawry/kiosk reference code).
    Pending,
    /// The customer must act: 3-D Secure, wallet approval, OTP.
    RequiresAction,
    /// Authorised, not captured yet.
    Authorized,
    /// Money received.
    Paid,
    /// Paid, and part of it was refunded.
    PartiallyRefunded,
    /// Paid, and all of it was refunded.
    Refunded,
    /// Cancelled before settlement (void).
    Voided,
    /// Declined or errored.
    Failed,
    /// The reference code or session expired unpaid.
    Expired,
    /// Cancelled by the customer or the merchant before payment.
    Cancelled,
}

impl PaymentStatus {
    /// Every status, in lifecycle order.
    pub const ALL: [Self; 10] = [
        Self::Pending,
        Self::RequiresAction,
        Self::Authorized,
        Self::Paid,
        Self::PartiallyRefunded,
        Self::Refunded,
        Self::Voided,
        Self::Failed,
        Self::Expired,
        Self::Cancelled,
    ];

    /// The snake-case name stored in the database.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Pending => "pending",
            Self::RequiresAction => "requires_action",
            Self::Authorized => "authorized",
            Self::Paid => "paid",
            Self::PartiallyRefunded => "partially_refunded",
            Self::Refunded => "refunded",
            Self::Voided => "voided",
            Self::Failed => "failed",
            Self::Expired => "expired",
            Self::Cancelled => "cancelled",
        }
    }

    /// Whether money was received (paid, possibly refunded since).
    #[must_use]
    pub const fn is_paid(self) -> bool {
        matches!(self, Self::Paid | Self::PartiallyRefunded | Self::Refunded)
    }

    /// Whether the payment is still open (may still be paid).
    #[must_use]
    pub const fn is_open(self) -> bool {
        matches!(
            self,
            Self::Pending | Self::RequiresAction | Self::Authorized
        )
    }

    /// Whether the payment ended without money received.
    #[must_use]
    pub const fn is_unsuccessful(self) -> bool {
        matches!(
            self,
            Self::Failed | Self::Expired | Self::Cancelled | Self::Voided
        )
    }

    fn rank(self) -> u8 {
        match self {
            Self::Pending => 0,
            Self::RequiresAction => 1,
            Self::Authorized => 2,
            Self::Failed | Self::Expired | Self::Cancelled => 3,
            Self::Paid => 4,
            Self::PartiallyRefunded => 5,
            Self::Refunded | Self::Voided => 6,
        }
    }

    /// Whether a payment in `self` may move to `next`. Updates only move forward, so a late or
    /// replayed "pending" or "failed" callback can never undo a payment:
    ///
    /// - open statuses move to any later status;
    /// - failed / expired / cancelled may still become paid or authorised (money that arrives
    ///   after an expiry is real and must be recorded), but not each other;
    /// - paid moves only to partially refunded, refunded or voided;
    /// - refunded and voided are final.
    #[must_use]
    pub fn can_transition_to(self, next: Self) -> bool {
        if self == next {
            return false;
        }
        match self {
            Self::Refunded | Self::Voided => false,
            Self::Failed | Self::Expired | Self::Cancelled => {
                matches!(next, Self::Authorized | Self::Paid)
            }
            Self::Paid | Self::PartiallyRefunded => {
                matches!(
                    next,
                    Self::PartiallyRefunded | Self::Refunded | Self::Voided
                )
            }
            Self::Authorized => !matches!(next, Self::Pending | Self::RequiresAction),
            Self::Pending | Self::RequiresAction => next.rank() > self.rank(),
        }
    }
}

impl fmt::Display for PaymentStatus {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for PaymentStatus {
    type Err = Error;

    fn from_str(value: &str) -> Result<Self, Error> {
        Self::ALL
            .into_iter()
            .find(|status| status.as_str() == value)
            .ok_or_else(|| Error::InvalidRequest(format!("`{value}` is not a payment status")))
    }
}

#[cfg(test)]
mod tests {
    use super::PaymentStatus::*;
    use super::*;

    #[test]
    fn names_round_trip() {
        for status in PaymentStatus::ALL {
            assert_eq!(status.as_str().parse::<PaymentStatus>().unwrap(), status);
            assert_eq!(
                serde_json::to_string(&status).unwrap(),
                format!("\"{status}\"")
            );
        }
        assert!("nope".parse::<PaymentStatus>().is_err());
    }

    #[test]
    fn paid_never_goes_back() {
        for next in [
            Pending,
            RequiresAction,
            Authorized,
            Failed,
            Expired,
            Cancelled,
        ] {
            assert!(!Paid.can_transition_to(next), "paid -> {next}");
        }
        assert!(Paid.can_transition_to(PartiallyRefunded));
        assert!(Paid.can_transition_to(Refunded));
        assert!(Paid.can_transition_to(Voided));
        assert!(PartiallyRefunded.can_transition_to(Refunded));
        assert!(!PartiallyRefunded.can_transition_to(Paid));
    }

    #[test]
    fn open_payments_move_forward_and_late_money_is_recorded() {
        assert!(Pending.can_transition_to(Paid));
        assert!(Pending.can_transition_to(RequiresAction));
        assert!(!RequiresAction.can_transition_to(Pending));
        assert!(Authorized.can_transition_to(Paid));
        assert!(Authorized.can_transition_to(Voided));
        assert!(!Authorized.can_transition_to(Pending));
        assert!(Expired.can_transition_to(Paid));
        assert!(Failed.can_transition_to(Paid));
        assert!(!Failed.can_transition_to(Expired));
        assert!(!Refunded.can_transition_to(Paid));
        assert!(!Voided.can_transition_to(Paid));
        assert!(!Pending.can_transition_to(Pending));
    }

    #[test]
    fn classification() {
        assert!(Refunded.is_paid());
        assert!(!Authorized.is_paid());
        assert!(RequiresAction.is_open());
        assert!(Voided.is_unsuccessful());
    }
}
