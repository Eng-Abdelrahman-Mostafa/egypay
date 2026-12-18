// Package signature holds the digests and encodings egypay's driver signatures are built from:
// HMAC-SHA256/512, HMAC-SHA3-512, SHA-256, constant-time comparison, RFC 3986 and PHP
// urlencode encoding. They are pinned by the egypay.signature.primitives vectors.
package signature

import (
	"crypto/hmac"
	"crypto/sha256"
	"crypto/sha3"
	"crypto/sha512"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"hash"
	"strings"
)

func mac(h func() hash.Hash, key, message []byte) []byte {
	m := hmac.New(h, key)
	m.Write(message)
	return m.Sum(nil)
}

// HMACSHA256 is the raw HMAC-SHA256 of message.
func HMACSHA256(key, message []byte) []byte { return mac(sha256.New, key, message) }

// HMACSHA256Hex is the lower-case hex HMAC-SHA256 of message.
func HMACSHA256Hex(key, message []byte) string { return hex.EncodeToString(HMACSHA256(key, message)) }

// HMACSHA256Base64 is the standard base64 HMAC-SHA256 of message.
func HMACSHA256Base64(key, message []byte) string {
	return base64.StdEncoding.EncodeToString(HMACSHA256(key, message))
}

// HMACSHA512Hex is the lower-case hex HMAC-SHA512 of message.
func HMACSHA512Hex(key, message []byte) string {
	return hex.EncodeToString(mac(sha512.New, key, message))
}

// HMACSHA3512Hex is the lower-case hex HMAC-SHA3-512 of message.
func HMACSHA3512Hex(key, message []byte) string {
	return hex.EncodeToString(mac(func() hash.Hash { return sha3.New512() }, key, message))
}

// SHA256Hex is the lower-case hex SHA-256 of message.
func SHA256Hex(message []byte) string {
	sum := sha256.Sum256(message)
	return hex.EncodeToString(sum[:])
}

// ConstantTimeEq compares two byte strings in constant time (for equal lengths).
func ConstantTimeEq(a, b []byte) bool {
	return len(a) == len(b) && subtle.ConstantTimeCompare(a, b) == 1
}

// HexEq compares two hex digests case-insensitively in constant time; an empty received digest
// never matches.
func HexEq(expected, received string) bool {
	expected = strings.ToLower(strings.TrimSpace(expected))
	received = strings.ToLower(strings.TrimSpace(received))
	return received != "" && ConstantTimeEq([]byte(expected), []byte(received))
}

// ExactEq compares a received value with the expected one exactly (after trimming the received
// value) in constant time; an empty received value never matches.
func ExactEq(expected, received string) bool {
	received = strings.TrimSpace(received)
	return received != "" && ConstantTimeEq([]byte(expected), []byte(received))
}

// RFC3986 percent-encodes everything but unreserved characters (upper-case hex).
func RFC3986(value string) string {
	var out strings.Builder
	for i := 0; i < len(value); i++ {
		b := value[i]
		if isAlnum(b) || b == '-' || b == '_' || b == '.' || b == '~' {
			out.WriteByte(b)
		} else {
			fmt.Fprintf(&out, "%%%02X", b)
		}
	}
	return out.String()
}

// PHPURLEncode encodes like PHP's urlencode: spaces as '+', '~' encoded.
func PHPURLEncode(value string) string {
	var out strings.Builder
	for i := 0; i < len(value); i++ {
		b := value[i]
		switch {
		case isAlnum(b) || b == '-' || b == '_' || b == '.':
			out.WriteByte(b)
		case b == ' ':
			out.WriteByte('+')
		default:
			fmt.Fprintf(&out, "%%%02X", b)
		}
	}
	return out.String()
}

func isAlnum(b byte) bool {
	return b >= '0' && b <= '9' || b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z'
}
