//! Secrets that never print, and redaction of payloads before they are stored or logged.

use std::fmt;

use serde::{Deserialize, Serialize, Serializer};
use serde_json::Value;

/// The replacement text for redacted values.
pub const REDACTED: &str = "[redacted]";

/// A credential: API key, secret key, HMAC secret, password.
///
/// `Debug`, `Display` and `Serialize` print `[redacted]`; only [`expose`](Self::expose) returns
/// the value. It deserializes from a plain string, so it can sit in config structs.
#[derive(Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(transparent)]
pub struct Secret(String);

impl Secret {
    /// Wrap a value.
    #[must_use]
    pub fn new(value: impl Into<String>) -> Self {
        Self(value.into())
    }

    /// The value. Only pass it to signing code or an outgoing request header.
    #[must_use]
    pub fn expose(&self) -> &str {
        &self.0
    }

    /// Whether the value is empty (an unconfigured credential).
    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.0.trim().is_empty()
    }
}

impl fmt::Debug for Secret {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(REDACTED)
    }
}

impl fmt::Display for Secret {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(REDACTED)
    }
}

impl Serialize for Secret {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.serialize_str(REDACTED)
    }
}

impl From<&str> for Secret {
    fn from(value: &str) -> Self {
        Self::new(value)
    }
}

impl From<String> for Secret {
    fn from(value: String) -> Self {
        Self(value)
    }
}

/// Key names whose values are always redacted, compared case-insensitively after removing `_`
/// and `-`.
const SENSITIVE_KEYS: &[&str] = &[
    "authorization",
    "apikey",
    "secretkey",
    "secret",
    "hmac",
    "hmacsecret",
    "password",
    "apipassword",
    "token",
    "authtoken",
    "paymenttoken",
    "clientsecret",
    "securekey",
    "serverkey",
    "privatekey",
    "publickey",
    "cvv",
    "cvc",
    "cardnumber",
    "pan",
    "cardtoken",
    "carddatatoken",
    "vendorkey",
    "providerkey",
    "signature",
    "securehash",
    "messagesignature",
    "hashkey",
    "hash",
    "sha512",
    "xkashiersignature",
    "myfatoorahsignature",
];

fn normalized(key: &str) -> String {
    key.chars()
        .filter(|c| *c != '_' && *c != '-')
        .flat_map(char::to_lowercase)
        .collect()
}

/// Whether a key name is sensitive.
#[must_use]
pub fn is_sensitive_key(key: &str) -> bool {
    let key = normalized(key);
    SENSITIVE_KEYS.contains(&key.as_str())
}

/// Redact `value` in place: values under sensitive keys, and any string that contains one of the
/// `secrets` (the driver's own credentials, which some providers echo back).
pub fn redact(value: &mut Value, secrets: &[&str]) {
    match value {
        Value::Object(map) => {
            for (key, entry) in map.iter_mut() {
                if is_sensitive_key(key) && !entry.is_null() {
                    *entry = Value::String(REDACTED.into());
                } else {
                    redact(entry, secrets);
                }
            }
        }
        Value::Array(items) => {
            for item in items {
                redact(item, secrets);
            }
        }
        Value::String(text) => {
            for secret in secrets {
                if secret.len() >= 4 && text.contains(secret) {
                    *text = text.replace(secret, REDACTED);
                }
            }
        }
        _ => {}
    }
}

/// A redacted copy of `value`.
#[must_use]
pub fn redacted(value: &Value, secrets: &[&str]) -> Value {
    let mut copy = value.clone();
    redact(&mut copy, secrets);
    copy
}

/// Redact secrets out of free text, such as a provider error message.
#[must_use]
pub fn redact_text(text: &str, secrets: &[&str]) -> String {
    let mut out = text.to_owned();
    for secret in secrets {
        if secret.len() >= 4 {
            out = out.replace(secret, REDACTED);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    #[test]
    fn secrets_never_print() {
        let secret = Secret::new("sk_live_123");
        assert_eq!(format!("{secret:?}"), REDACTED);
        assert_eq!(secret.to_string(), REDACTED);
        assert_eq!(serde_json::to_string(&secret).unwrap(), "\"[redacted]\"");
        assert_eq!(secret.expose(), "sk_live_123");
        let parsed: Secret = serde_json::from_str("\"abc\"").unwrap();
        assert_eq!(parsed.expose(), "abc");
        assert!(Secret::new("  ").is_empty());
    }

    #[test]
    fn payloads_are_redacted_by_key_and_by_value() {
        let mut payload = json!({
            "amount": 100,
            "api_key": "k",
            "Secret-Key": "s",
            "obj": {"hmac": "abc", "note": "token=sk_live_123&x=1", "source_data": {"pan": "4111"}},
            "items": [{"client_secret": "cs"}, "sk_live_123"],
            "token": null
        });
        redact(&mut payload, &["sk_live_123"]);
        assert_eq!(payload["amount"], 100);
        assert_eq!(payload["api_key"], REDACTED);
        assert_eq!(payload["Secret-Key"], REDACTED);
        assert_eq!(payload["obj"]["hmac"], REDACTED);
        assert_eq!(payload["obj"]["note"], "token=[redacted]&x=1");
        assert_eq!(payload["obj"]["source_data"]["pan"], REDACTED);
        assert_eq!(payload["items"][0]["client_secret"], REDACTED);
        assert_eq!(payload["items"][1], REDACTED);
        assert!(payload["token"].is_null());
        assert_eq!(
            redact_text("bad key sk_live_123", &["sk_live_123", ""]),
            "bad key [redacted]"
        );
    }
}
