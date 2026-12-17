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

    /// A database, queue or other framework error.
    #[error("{0}")]
    Framework(String),
}

impl Error {
    /// Whether the provider may have carried out the request despite the error: a transport
    /// failure, an unreadable answer, or a server error. Money-moving calls that fail this way
    /// stay pending instead of being released.
    #[must_use]
    pub fn is_ambiguous(&self) -> bool {
        match self {
            Self::Http { .. } | Self::Decode { .. } => true,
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
            Self::InvalidRequest(_) | Self::Decode { .. } | Self::Unsupported { .. } => 400,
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
        error
            .downcast_ref::<Self>()
            .cloned()
            .unwrap_or_else(|| Self::Framework(format!("{error:#}")))
    }
}

/// `Result` with [`Error`].
pub type Result<T, E = Error> = std::result::Result<T, E>;
