//! Errors.

use std::fmt;

/// An operation a gateway may or may not support.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum Operation {
    /// Start a payment.
    Checkout,
    /// Ask the provider for a payment's current state.
    Inquire,
    /// Return money for a paid payment.
    Refund,
    /// Cancel an authorised or same-day payment before settlement.
    Void,
    /// Capture an authorised payment.
    Capture,
    /// Cancel an unpaid reference code or order.
    Cancel,
    /// Verify and parse a webhook.
    Webhook,
    /// Verify a browser return (redirect) callback.
    Return,
    /// Charge a card saved earlier (a token from a payment with `save_card`).
    ChargeSavedCard,
    /// Send money out (a payout).
    Payout,
    /// Complete a payment the payer approved (PayPal's capture of an approved order).
    Complete,
}

impl Operation {
    /// The snake-case name.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Checkout => "checkout",
            Self::Inquire => "inquire",
            Self::Refund => "refund",
            Self::Void => "void",
            Self::Capture => "capture",
            Self::Cancel => "cancel",
            Self::Webhook => "webhook",
            Self::Return => "return",
            Self::ChargeSavedCard => "charge_saved_card",
            Self::Payout => "payout",
            Self::Complete => "complete",
        }
    }
}

impl fmt::Display for Operation {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

/// Everything that can go wrong in egypay.
///
/// Messages never contain credentials. Provider error messages are copied as the provider sent
/// them, after redaction.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
#[non_exhaustive]
pub enum Error {
    /// No driver is registered under this name.
    #[error("payment driver `{0}` is not registered")]
    UnknownDriver(String),

    /// The driver's credentials are missing a value it needs.
    #[error("payment driver `{driver}` is not configured: `{missing}` is missing")]
    NotConfigured {
        /// The driver.
        driver: String,
        /// The missing key.
        missing: String,
    },

    /// The request is invalid before anything was sent.
    #[error("invalid payment request: {0}")]
    InvalidRequest(String),

    /// The provider offers no API for this operation.
    #[error("payment driver `{driver}` does not support `{operation}`")]
    Unsupported {
        /// The driver.
        driver: String,
        /// The operation.
        operation: Operation,
    },

    /// The provider answered with an error.
    #[error("payment provider `{driver}` refused the request{}: {message}", code.as_deref().map(|code| format!(" ({code})")).unwrap_or_default())]
    Provider {
        /// The driver.
        driver: String,
        /// The HTTP status, when there was a response.
        status: Option<u16>,
        /// The provider's error code.
        code: Option<String>,
        /// The provider's message.
        message: String,
    },

    /// The provider couldn't be reached, or timed out.
    #[error("payment provider `{driver}` could not be reached: {message}")]
    Http {
        /// The driver.
        driver: String,
        /// What happened.
        message: String,
        /// Whether it was a timeout (the outcome of a create call is then unknown).
        timeout: bool,
        /// Whether a connection may have been established, so the provider may have received the
        /// request. `false` only when it certainly wasn't (connection refused, DNS failure).
        connected: bool,
    },

    /// The gateway's circuit is open after repeated failures: no request was sent.
    #[error("payment driver `{driver}` is temporarily unavailable (circuit open)")]
    CircuitOpen {
        /// The driver config name.
        driver: String,
    },

    /// The gateway can't take this checkout: disabled, or the method, currency or amount is outside
    /// what it accepts. No request was sent.
    #[error("payment driver `{driver}` is not available: {reason}")]
    Unavailable {
        /// The driver config name.
        driver: String,
        /// Why.
        reason: String,
    },

    /// The provider's response or payload has an unexpected shape.
    #[error("unexpected response from `{driver}`: {message}")]
    Decode {
        /// The driver.
        driver: String,
        /// What was wrong.
        message: String,
    },

    /// A webhook or return callback carried no signature.
    #[error("the `{driver}` callback is not signed")]
    MissingSignature {
        /// The driver.
        driver: String,
    },

    /// A webhook or return callback's signature doesn't match.
    #[error("the `{driver}` callback signature is invalid")]
    InvalidSignature {
        /// The driver.
        driver: String,
    },

    /// A signed timestamp is outside the configured tolerance.
    #[error("the `{driver}` callback is too old or from the future")]
    StaleCallback {
        /// The driver.
        driver: String,
    },

    /// No transaction with this reference (in the current tenant and provider).
    #[error("payment `{0}` was not found")]
    NotFound(String),

    /// An idempotency key was reused for a different request.
    #[error("idempotency key `{0}` was already used for a different request")]
    IdempotencyConflict(String),

    /// The refund would exceed what was paid and not yet refunded.
    #[error("cannot refund {requested}: only {refundable} is refundable")]
    RefundExceedsPaid {
        /// Requested, formatted.
        requested: String,
        /// Still refundable, formatted.
        refundable: String,
    },

    /// The transaction is not in a state that allows the operation.
    #[error("payment `{reference}` is {status} and cannot be {operation}")]
    InvalidState {
        /// The transaction reference.
        reference: String,
        /// Its current status.
        status: String,
        /// What was attempted, as a past participle ("refunded").
        operation: String,
    },

    /// The configuration is invalid.
    #[error("egypay is misconfigured: {0}")]
    Config(String),

    /// A currency conversion failed (`amount_too_small`, `rate_not_found`, `rounding_necessary`,
    /// `invalid_rate`, `currency_mismatch`, `refund_exceeds_paid`, `overflow`).
    #[error("currency conversion failed: {code}")]
    Fx {
        /// The wire code.
        code: String,
    },

    /// The routing rules don't allow this gateway, method or currency for the intent (wire code
    /// `not_allowed_by_rules`).
    #[error("`{gateway}` is not allowed for this payment by the routing rules{}", reason.as_deref().map(|reason| format!(" ({reason})")).unwrap_or_default())]
    NotAllowed {
        /// The gateway asked for.
        gateway: String,
        /// The rule or reason that excluded it, when known.
        reason: Option<String>,
    },

    /// No gateway can take the payment under the routing rules (wire code `no_gateway`).
    #[error("no gateway can take this payment under the routing rules")]
    NoGateway,

    /// A database, queue or other framework error.
    #[error("{0}")]
    Framework(String),

    /// A database error. `retryable` marks the transient ones (a deadlock, a serialization
    /// failure, a lock wait timeout, a busy SQLite database): egypay's transactions retry those.
    #[error("{message}")]
    Database {
        /// The error, with its context.
        message: String,
        /// Whether running the transaction again may succeed.
        retryable: bool,
    },
}

/// 4xx statuses that don't prove the provider did nothing: a request timeout, a conflict (often a
/// duplicate of something it did), "too early" and rate limiting.
const IN_DOUBT_4XX: [u16; 4] = [408, 409, 425, 429];

impl Error {
    /// Whether the provider may have carried out the request despite the error: a transport
    /// failure, an unreadable answer, a server error, or a 408, 409, 425 or 429. Money-moving calls that fail this way
    /// stay pending instead of being released.
    #[must_use]
    pub fn is_ambiguous(&self) -> bool {
        match self {
            Self::Http {
                connected, timeout, ..
            } => *connected || *timeout,
            Self::Decode { .. } => true,
            Self::Provider { status, .. } => {
                status.is_some_and(|status| status >= 500 || IN_DOUBT_4XX.contains(&status))
            }
            _ => false,
        }
    }

    /// Whether a checkout that failed with this error certainly created nothing at the provider,
    /// so routing may try the next gateway: the driver is unknown, not configured, unavailable or
    /// unsupported, its circuit is open, the request was invalid before it was sent, the
    /// connection was never established, or the provider explicitly refused it (a 4xx other than
    /// 408, 409, 425 and 429). A timeout, a server error, an unreadable answer or a connection that broke
    /// after the request was sent never allows failover: the provider may hold the payment.
    #[must_use]
    pub fn allows_failover(&self) -> bool {
        match self {
            Self::UnknownDriver(_)
            | Self::NotConfigured { .. }
            | Self::Unsupported { .. }
            | Self::InvalidRequest(_)
            | Self::CircuitOpen { .. }
            | Self::Fx { .. }
            | Self::Unavailable { .. } => true,
            Self::Http {
                connected, timeout, ..
            } => !*connected && !*timeout,
            Self::Provider {
                status: Some(status),
                ..
            } => (400..500).contains(status) && !IN_DOUBT_4XX.contains(status),
            _ => false,
        }
    }

    /// Whether this failure says the gateway is unhealthy (counted by the circuit breaker): a
    /// transport failure or a server error.
    #[must_use]
    pub fn is_outage(&self) -> bool {
        match self {
            Self::Http { .. } => true,
            Self::Provider { status, .. } => status.is_some_and(|status| status >= 500),
            _ => false,
        }
    }

    /// The HTTP status a webhook endpoint answers with for this error.
    #[must_use]
    pub fn webhook_status(&self) -> u16 {
        match self {
            Self::UnknownDriver(_) | Self::NotFound(_) => 404,
            Self::MissingSignature { .. }
            | Self::InvalidSignature { .. }
            | Self::StaleCallback { .. }
            | Self::NotConfigured { .. } => 401,
            Self::InvalidRequest(_)
            | Self::Decode { .. }
            | Self::Unsupported { .. }
            | Self::Unavailable { .. } => 400,
            // A verification key couldn't be fetched: the provider retries later.
            Self::CircuitOpen { .. } | Self::Http { .. } => 503,
            Self::Fx { .. } | Self::NoGateway => 422,
            Self::NotAllowed { .. } => 403,
            Self::IdempotencyConflict(_) | Self::InvalidState { .. } => 409,
            _ => 500,
        }
    }

    /// Whether this is a signature failure (missing, invalid or stale).
    #[must_use]
    pub const fn is_signature_failure(&self) -> bool {
        matches!(
            self,
            Self::MissingSignature { .. }
                | Self::InvalidSignature { .. }
                | Self::StaleCallback { .. }
        )
    }

    /// A connection to `driver`'s provider that was refused: nothing was sent (for tests and
    /// custom drivers).
    #[must_use]
    pub fn connection_refused(driver: &str) -> Self {
        Self::Http {
            driver: driver.to_owned(),
            message: "connection refused".into(),
            timeout: false,
            connected: false,
        }
    }

    /// A call to `driver`'s provider that timed out after the request was sent: the outcome is
    /// unknown (for tests and custom drivers).
    #[must_use]
    pub fn timed_out(driver: &str) -> Self {
        Self::Http {
            driver: driver.to_owned(),
            message: "operation timed out".into(),
            timeout: true,
            connected: true,
        }
    }

    pub(crate) fn decode(driver: &str, message: impl Into<String>) -> Self {
        Self::Decode {
            driver: driver.to_owned(),
            message: message.into(),
        }
    }

    pub(crate) fn unsupported(driver: &str, operation: Operation) -> Self {
        Self::Unsupported {
            driver: driver.to_owned(),
            operation,
        }
    }

    pub(crate) fn invalid_signature(driver: &str) -> Self {
        Self::InvalidSignature {
            driver: driver.to_owned(),
        }
    }

    pub(crate) fn missing_signature(driver: &str) -> Self {
        Self::MissingSignature {
            driver: driver.to_owned(),
        }
    }
}

impl From<laravel::Error> for Error {
    /// An egypay error that travelled through the framework (a transaction callback, a job)
    /// comes back as itself; anything else becomes [`Error::Framework`].
    fn from(error: laravel::Error) -> Self {
        if let Some(own) = error.downcast_ref::<Self>() {
            return own.clone();
        }
        if let Some(database) = error.downcast_ref::<laravel::db::DatabaseError>() {
            return Self::Database {
                message: format!("{error:#}"),
                retryable: transient(database),
            };
        }
        Self::Framework(format!("{error:#}"))
    }
}

/// A deadlock, serialization failure, lock wait timeout or busy SQLite database.
fn transient(error: &laravel::db::DatabaseError) -> bool {
    use laravel::db::ErrorKind;
    error.as_server_error().is_some_and(|server| {
        matches!(
            server.kind,
            ErrorKind::Deadlock
                | ErrorKind::SerializationFailure
                | ErrorKind::Busy
                | ErrorKind::Locked
        ) || matches!(server.mysql_errno, Some(1020 | 1205 | 1213))
    })
}

/// `Result` with [`Error`].
pub type Result<T, E = Error> = std::result::Result<T, E>;

#[cfg(test)]
mod tests {
    use super::*;

    fn provider(status: u16) -> Error {
        Error::Provider {
            driver: "x".into(),
            status: Some(status),
            code: None,
            message: String::new(),
        }
    }

    #[test]
    fn only_clear_refusals_fail_over() {
        for status in [400, 401, 403, 404, 422] {
            assert!(provider(status).allows_failover(), "{status}");
            assert!(!provider(status).is_ambiguous(), "{status}");
        }
        for status in [408, 409, 425, 429, 500, 502, 503, 504] {
            assert!(!provider(status).allows_failover(), "{status}");
            assert!(provider(status).is_ambiguous(), "{status}");
        }
        assert!(Error::timed_out("x").is_ambiguous());
        assert!(!Error::timed_out("x").allows_failover());
    }
}
