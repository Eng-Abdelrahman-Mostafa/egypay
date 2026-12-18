package gateway

import (
	"slices"
	"strings"
)

var sensitiveKeys = []string{
	"authorization", "apikey", "secretkey", "secret", "hmac", "hmacsecret", "password",
	"apipassword", "token", "authtoken", "paymenttoken", "clientsecret", "securekey", "serverkey",
	"privatekey", "publickey", "cvv", "cvc", "cardnumber", "pan", "cardtoken", "carddatatoken",
	"vendorkey", "providerkey", "signature", "securehash", "messagesignature", "hashkey", "hash",
	"sha512", "xkashiersignature", "myfatoorahsignature",
}

func normalizedKey(key string) string {
	var out strings.Builder
	for _, r := range key {
		if r == '_' || r == '-' {
			continue
		}
		out.WriteString(strings.ToLower(string(r)))
	}
	return out.String()
}

// IsSensitiveKey reports a key whose value is always redacted (compared lower case without '_'
// and '-').
func IsSensitiveKey(key string) bool { return slices.Contains(sensitiveKeys, normalizedKey(key)) }

// Redacted returns a copy of a JSON value (as decoded by DecodeJSON) with the values under
// sensitive keys and every occurrence of a secret (at least 4 characters) replaced.
func RedactedValue(value any, secrets []string) any {
	switch v := value.(type) {
	case map[string]any:
		out := make(map[string]any, len(v))
		for key, entry := range v {
			if IsSensitiveKey(key) && entry != nil {
				out[key] = Redacted
			} else {
				out[key] = RedactedValue(entry, secrets)
			}
		}
		return out
	case []any:
		out := make([]any, len(v))
		for i, item := range v {
			out[i] = RedactedValue(item, secrets)
		}
		return out
	case string:
		return RedactText(v, secrets)
	}
	return value
}

// RedactText replaces every occurrence of a secret (at least 4 characters) in text.
func RedactText(text string, secrets []string) string {
	for _, secret := range secrets {
		if len(secret) >= 4 && strings.Contains(text, secret) {
			text = strings.ReplaceAll(text, secret, Redacted)
		}
	}
	return text
}
