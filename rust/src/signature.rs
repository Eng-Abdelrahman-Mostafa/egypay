//! Hashing and constant-time comparison helpers the drivers sign and verify with.

use base64::Engine as _;
use hmac::{Hmac, Mac};
use sha2::{Digest, Sha256, Sha512};
use sha3::Sha3_512;
use subtle::ConstantTimeEq;

fn mac<M: Mac + hmac::digest::KeyInit>(key: &[u8], message: &[u8]) -> Vec<u8> {
    let mut mac = <M as hmac::digest::KeyInit>::new_from_slice(key)
        .unwrap_or_else(|_| unreachable!("HMAC accepts keys of any length"));
    mac.update(message);
    mac.finalize().into_bytes().to_vec()
}

/// `HMAC-SHA256(key, message)` raw bytes.
#[must_use]
pub fn hmac_sha256(key: &[u8], message: &[u8]) -> Vec<u8> {
    mac::<Hmac<Sha256>>(key, message)
}

/// `HMAC-SHA256` as lower-case hex.
#[must_use]
pub fn hmac_sha256_hex(key: &[u8], message: &[u8]) -> String {
    hex::encode(hmac_sha256(key, message))
}

/// `HMAC-SHA256` as standard Base64.
#[must_use]
pub fn hmac_sha256_base64(key: &[u8], message: &[u8]) -> String {
    base64::engine::general_purpose::STANDARD.encode(hmac_sha256(key, message))
}

/// `HMAC-SHA512` as lower-case hex.
#[must_use]
pub fn hmac_sha512_hex(key: &[u8], message: &[u8]) -> String {
    hex::encode(mac::<Hmac<Sha512>>(key, message))
}

/// `HMAC-SHA3-512` as lower-case hex.
#[must_use]
pub fn hmac_sha3_512_hex(key: &[u8], message: &[u8]) -> String {
    hex::encode(mac::<Hmac<Sha3_512>>(key, message))
}

/// Plain `SHA-256` as lower-case hex (Fawry signs this way, not with an HMAC).
#[must_use]
pub fn sha256_hex(message: &[u8]) -> String {
    hex::encode(Sha256::digest(message))
}

/// Compare two byte strings in constant time (for equal lengths).
#[must_use]
pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && bool::from(a.ct_eq(b))
}

/// Compare two hex digests in constant time, ignoring letter case and surrounding whitespace.
#[must_use]
pub fn hex_eq(expected: &str, received: &str) -> bool {
    let expected = expected.trim().to_ascii_lowercase();
    let received = received.trim().to_ascii_lowercase();
    !received.is_empty() && constant_time_eq(expected.as_bytes(), received.as_bytes())
}

/// Compare two Base64 or other exact strings in constant time.
#[must_use]
pub fn exact_eq(expected: &str, received: &str) -> bool {
    let received = received.trim();
    !received.is_empty() && constant_time_eq(expected.as_bytes(), received.as_bytes())
}

/// Percent-encode a value the RFC 3986 way (`encodeURIComponent`: unreserved characters stay,
/// space becomes `%20`).
#[must_use]
pub fn rfc3986(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for byte in value.bytes() {
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_' | b'.' | b'~') {
            out.push(byte as char);
        } else {
            out.push_str(&format!("%{byte:02X}"));
        }
    }
    out
}

/// Percent-encode a value the way PHP's `http_build_query` does (`urlencode`: space becomes `+`,
/// `~` is encoded).
#[must_use]
pub fn php_urlencode(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for byte in value.bytes() {
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_' | b'.') {
            out.push(byte as char);
        } else if byte == b' ' {
            out.push('+');
        } else {
            out.push_str(&format!("%{byte:02X}"));
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn known_digests() {
        // RFC 4231 test case 2.
        assert_eq!(
            hmac_sha256_hex(b"Jefe", b"what do ya want for nothing?"),
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"
        );
        assert_eq!(
            hmac_sha512_hex(b"Jefe", b"what do ya want for nothing?"),
            "164b7a7bfcf819e2e395fbe73b56e0a387bd64222e831fd610270cd7ea2505549758bf75c05a994a6d034f65f8f0e6fdcaeab1a34d4a6b4b636e070a38bce737"
        );
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        // NIST HMAC-SHA3-512 example (key = 0x00..0x3f, "Sample message for keylen<blocklen").
        let key: Vec<u8> = (0u8..64).collect();
        assert_eq!(
            hmac_sha3_512_hex(&key, b"Sample message for keylen<blocklen"),
            "4efd629d6c71bf86162658f29943b1c308ce27cdfa6db0d9c3ce81763f9cbce5f7ebe9868031db1a8f8eb7b6b95e5c5e3f657a8996c86a2f6527e307f0213196"
        );
    }

    #[test]
    fn comparisons() {
        assert!(hex_eq("ABcd", " abcd "));
        assert!(!hex_eq("abcd", ""));
        assert!(!hex_eq("abcd", "abce"));
        assert!(exact_eq("a/b+=", "a/b+="));
        assert!(!exact_eq("a", "A"));
        assert!(!constant_time_eq(b"ab", b"abc"));
    }

    #[test]
    fn encodings() {
        assert_eq!(
            rfc3986("online | e-commerce~"),
            "online%20%7C%20e-commerce~"
        );
        assert_eq!(php_urlencode("a b~c@"), "a+b%7Ec%40");
    }
}
