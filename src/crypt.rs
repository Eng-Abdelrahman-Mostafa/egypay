//! Values encrypted by Laravel's `Crypt` facade.
//!
//! Laravel's `Crypt::encrypt($value)` serializes the value with PHP's `serialize()` and encrypts
//! it with the application key: AES-256-CBC (or the configured cipher) with a random IV, a
//! SHA-256 HMAC over `base64(iv) . base64(ciphertext)`, and the envelope
//! `base64(json({"iv", "value", "mac", "tag"}))`. `Crypt::encryptString($value)` skips the
//! serialization. spatie/laravel-settings stores encrypted properties with `Crypt::encrypt`.
//!
//! The envelope is the framework's own [`Encrypter`] (with key rotation through previous keys);
//! this module adds the PHP side: [`php_unserialize`] / [`php_serialize`] for the scalars a
//! setting holds, and [`LaravelCrypt`] which combines both.

use laravel::crypt::{Cipher, Encrypter};
use serde_json::{Number, Value};

use crate::error::{Error, Result};

/// Decrypts (and encrypts) values the way Laravel's `Crypt` facade does.
#[derive(Clone)]
pub struct LaravelCrypt {
    encrypter: Encrypter,
}

impl std::fmt::Debug for LaravelCrypt {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("LaravelCrypt")
            .field("cipher", &self.encrypter.cipher())
            .finish_non_exhaustive()
    }
}

impl LaravelCrypt {
    /// With `key` (`base64:…` as in `APP_KEY`, or the raw key bytes) and AES-256-CBC, Laravel's
    /// default cipher.
    ///
    /// # Errors
    ///
    /// [`Error::Config`] for a key of the wrong size or bad base64.
    pub fn new(key: &str) -> Result<Self> {
        Self::with_cipher(key, Cipher::Aes256Cbc)
    }

    /// With `key` and `cipher`.
    ///
    /// # Errors
    ///
    /// [`Error::Config`] for a key that doesn't fit the cipher.
    pub fn with_cipher(key: &str, cipher: Cipher) -> Result<Self> {
        let encrypter = Encrypter::new(key, cipher)
            .map_err(|error| Error::Config(format!("invalid encryption key: {error}")))?;
        Ok(Self { encrypter })
    }

    /// With the framework's encrypter (the application key and its previous keys).
    #[must_use]
    pub fn from_encrypter(encrypter: Encrypter) -> Self {
        Self { encrypter }
    }

    /// With the application's key (`APP_KEY`, `APP_PREVIOUS_KEYS`, `APP_CIPHER`).
    ///
    /// # Errors
    ///
    /// [`Error::Config`] when there is no valid application key.
    pub fn from_app() -> Result<Self> {
        app_encrypter().map(Self::from_encrypter)
    }

    /// Decrypt a `Crypt::encrypt` payload and unserialize the PHP value inside.
    ///
    /// # Errors
    ///
    /// [`Error::Config`] when the payload is invalid, tampered with (bad MAC), encrypted with
    /// another key, or holds a PHP value other than a scalar or a list/map of scalars.
    pub fn decrypt(&self, payload: &str) -> Result<Value> {
        let serialized = self.decrypt_string(payload)?;
        php_unserialize(&serialized)
    }

    /// Decrypt a `Crypt::encryptString` payload.
    ///
    /// # Errors
    ///
    /// As [`decrypt`](Self::decrypt).
    pub fn decrypt_string(&self, payload: &str) -> Result<String> {
        self.encrypter
            .decrypt_string(payload)
            .map_err(|error| Error::Config(format!("cannot decrypt a value: {error}")))
    }

    /// Encrypt like `Crypt::encrypt($value)`.
    ///
    /// # Errors
    ///
    /// When the value can't be serialized or the system has no randomness.
    pub fn encrypt(&self, value: &Value) -> Result<String> {
        self.encrypt_string(&php_serialize(value)?)
    }

    /// Encrypt like `Crypt::encryptString($value)`.
    ///
    /// # Errors
    ///
    /// When the system has no randomness.
    pub fn encrypt_string(&self, value: &str) -> Result<String> {
        self.encrypter
            .encrypt_string(value)
            .map_err(|error| Error::Config(format!("cannot encrypt a value: {error}")))
    }
}

/// The application's encrypter (from `APP_KEY`, `APP_PREVIOUS_KEYS` and `APP_CIPHER`).
///
/// # Errors
///
/// [`Error::Config`] when there is no valid key.
pub fn app_encrypter() -> Result<Encrypter> {
    let config = laravel::config();
    Encrypter::from_config(&config.app)
        .map_err(|error| Error::Config(format!("the application key can't be used: {error}")))
}

/// Serialize a JSON value as PHP's `serialize()` would: strings (`s:<bytes>:"…";`), integers,
/// floats, booleans, null and arrays (lists and maps).
///
/// # Errors
///
/// [`Error::Config`] for a number PHP can't represent.
pub fn php_serialize(value: &Value) -> Result<String> {
    let mut out = String::new();
    write_value(&mut out, value)?;
    Ok(out)
}

fn write_value(out: &mut String, value: &Value) -> Result<()> {
    use std::fmt::Write as _;
    match value {
        Value::Null => out.push_str("N;"),
        Value::Bool(flag) => {
            let _ = write!(out, "b:{};", u8::from(*flag));
        }
        Value::Number(number) => {
            if let Some(int) = number.as_i64() {
                let _ = write!(out, "i:{int};");
            } else if let Some(float) = number.as_f64() {
                let _ = write!(out, "d:{float};");
            } else {
                return Err(Error::Config(format!("{number} can't be serialized")));
            }
        }
        Value::String(text) => {
            let _ = write!(out, "s:{}:\"{text}\";", text.len());
        }
        Value::Array(items) => {
            let _ = write!(out, "a:{}:{{", items.len());
            for (index, item) in items.iter().enumerate() {
                let _ = write!(out, "i:{index};");
                write_value(out, item)?;
            }
            out.push('}');
        }
        Value::Object(map) => {
            let _ = write!(out, "a:{}:{{", map.len());
            for (key, item) in map {
                let _ = write!(out, "s:{}:\"{key}\";", key.len());
                write_value(out, item)?;
            }
            out.push('}');
        }
    }
    Ok(())
}

/// Unserialize a PHP `serialize()` string holding a scalar or an array of scalars and arrays.
/// Objects (`O:`/`C:`) are refused: unserializing them is how PHP object injection works, and a
/// settings value never needs one.
///
/// # Errors
///
/// [`Error::Config`] for malformed input, trailing bytes, or an object.
pub fn php_unserialize(input: &str) -> Result<Value> {
    let mut parser = Parser {
        bytes: input.as_bytes(),
        at: 0,
        depth: 0,
    };
    let value = parser.value()?;
    if parser.at != parser.bytes.len() {
        return Err(parser.error("trailing data"));
    }
    Ok(value)
}

struct Parser<'a> {
    bytes: &'a [u8],
    at: usize,
    depth: usize,
}

impl Parser<'_> {
    fn error(&self, what: &str) -> Error {
        Error::Config(format!(
            "invalid PHP serialized value at byte {}: {what}",
            self.at
        ))
    }

    fn expect(&mut self, byte: u8) -> Result<()> {
        if self.bytes.get(self.at) == Some(&byte) {
            self.at += 1;
            Ok(())
        } else {
            Err(self.error(&format!("expected `{}`", byte as char)))
        }
    }

    fn until(&mut self, end: u8) -> Result<&str> {
        let start = self.at;
        let length = self.bytes[start..]
            .iter()
            .position(|byte| *byte == end)
            .ok_or_else(|| self.error(&format!("missing `{}`", end as char)))?;
        self.at = start + length + 1;
        std::str::from_utf8(&self.bytes[start..start + length]).map_err(|_| self.error("not UTF-8"))
    }

    fn integer(&mut self, end: u8) -> Result<i64> {
        let text = self.until(end)?.to_owned();
        text.parse()
            .map_err(|_| self.error(&format!("`{text}` is not an integer")))
    }

    fn value(&mut self) -> Result<Value> {
        let tag = *self
            .bytes
            .get(self.at)
            .ok_or_else(|| self.error("unexpected end"))?;
        self.at += 1;
        match tag {
            b'N' => {
                self.expect(b';')?;
                Ok(Value::Null)
            }
            b'b' => {
                self.expect(b':')?;
                match self.integer(b';')? {
                    0 => Ok(Value::Bool(false)),
                    1 => Ok(Value::Bool(true)),
                    _ => Err(self.error("a boolean is 0 or 1")),
                }
            }
            b'i' => {
                self.expect(b':')?;
                Ok(Value::Number(self.integer(b';')?.into()))
            }
            b'd' => {
                self.expect(b':')?;
                let text = self.until(b';')?.to_owned();
                let float: f64 = text
                    .parse()
                    .map_err(|_| self.error(&format!("`{text}` is not a float")))?;
                Number::from_f64(float)
                    .map(Value::Number)
                    .ok_or_else(|| self.error("a float that JSON can't hold"))
            }
            b's' => {
                self.expect(b':')?;
                let length = usize::try_from(self.integer(b':')?)
                    .map_err(|_| self.error("negative string length"))?;
                self.expect(b'"')?;
                let end = self
                    .at
                    .checked_add(length)
                    .filter(|end| *end <= self.bytes.len())
                    .ok_or_else(|| self.error("string longer than the input"))?;
                let text = std::str::from_utf8(&self.bytes[self.at..end])
                    .map_err(|_| self.error("string is not UTF-8"))?
                    .to_owned();
                self.at = end;
                self.expect(b'"')?;
                self.expect(b';')?;
                Ok(Value::String(text))
            }
            b'a' => {
                self.depth += 1;
                if self.depth > 32 {
                    return Err(self.error("nested too deeply"));
                }
                self.expect(b':')?;
                let count = usize::try_from(self.integer(b':')?)
                    .map_err(|_| self.error("negative array length"))?;
                self.expect(b'{')?;
                let mut entries = Vec::with_capacity(count.min(1024));
                for _ in 0..count {
                    let key = match self.value()? {
                        Value::Number(number) => number.to_string(),
                        Value::String(text) => text,
                        _ => return Err(self.error("array keys are integers or strings")),
                    };
                    let value = self.value()?;
                    entries.push((key, value));
                }
                self.expect(b'}')?;
                self.depth -= 1;
                let is_list = entries
                    .iter()
                    .enumerate()
                    .all(|(index, (key, _))| *key == index.to_string());
                Ok(if is_list {
                    Value::Array(entries.into_iter().map(|(_, value)| value).collect())
                } else {
                    Value::Object(entries.into_iter().collect())
                })
            }
            b'O' | b'C' | b'r' | b'R' | b'E' => {
                Err(self.error("objects and references are refused"))
            }
            other => Err(self.error(&format!("unknown type `{}`", other as char))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn php_values_round_trip() {
        for (value, serialized) in [
            (json!(null), "N;"),
            (json!(true), "b:1;"),
            (json!(false), "b:0;"),
            (json!(42), "i:42;"),
            (json!(-7), "i:-7;"),
            (json!("abc"), "s:3:\"abc\";"),
            (json!("مرحبا"), "s:10:\"مرحبا\";"),
            (json!("a\"b;c"), "s:5:\"a\"b;c\";"),
            (json!(["x", 1]), "a:2:{i:0;s:1:\"x\";i:1;i:1;}"),
            (
                json!({"key": "v", "n": null}),
                "a:2:{s:3:\"key\";s:1:\"v\";s:1:\"n\";N;}",
            ),
        ] {
            assert_eq!(php_serialize(&value).unwrap(), serialized);
            assert_eq!(php_unserialize(serialized).unwrap(), value);
        }
        assert_eq!(php_unserialize("d:1.5;").unwrap(), json!(1.5));
    }

    #[test]
    fn malformed_and_dangerous_input_is_refused() {
        for bad in [
            "",
            "s:5:\"abc\";",
            "s:3:\"abc\"",
            "i:x;",
            "b:2;",
            "N;N;",
            "O:8:\"stdClass\":0:{}",
            "C:3:\"Foo\":0:{}",
            "a:1:{i:0;O:1:\"X\":0:{}}",
            "s:-1:\"\";",
            "a:1:{N;i:1;}",
        ] {
            assert!(php_unserialize(bad).is_err(), "{bad} should be refused");
        }
        let deep = "a:1:{i:0;".repeat(40) + "N;" + &"}".repeat(40);
        assert!(php_unserialize(&deep).is_err());
    }

    #[test]
    fn crypt_round_trips_and_rejects_tampering() {
        let key = Encrypter::generate_key(Cipher::Aes256Cbc);
        let crypt = LaravelCrypt::new(&key).unwrap();
        let payload = crypt.encrypt(&json!("sk_test_secret")).unwrap();
        assert_eq!(crypt.decrypt(&payload).unwrap(), json!("sk_test_secret"));
        let other = LaravelCrypt::new(&Encrypter::generate_key(Cipher::Aes256Cbc)).unwrap();
        assert!(other.decrypt(&payload).is_err());
        assert!(LaravelCrypt::new("base64:short").is_err());
        assert!(format!("{crypt:?}").contains("Aes256Cbc"));
    }
}
