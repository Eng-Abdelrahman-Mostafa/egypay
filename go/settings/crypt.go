// Package settings reads driver credentials the way a Laravel application stores them with
// spatie/laravel-settings: one row per property of a settings group, some payloads encrypted
// with Laravel's Crypt facade.
//
// It holds the pure parts of the reader: Laravel encryption ([Crypt]), PHP serialization
// ([Serialize], [Unserialize]) and the mapping of settings rows to a driver config
// ([Credentials], [CredentialMap]). The rows themselves come from a [Provider].
package settings

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strings"
	"unicode/utf8"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Cipher is one of the ciphers Laravel's encrypter supports.
type Cipher string

// The ciphers.
const (
	AES128CBC Cipher = "aes-128-cbc"
	// AES256CBC is Laravel's default cipher.
	AES256CBC Cipher = "aes-256-cbc"
	AES128GCM Cipher = "aes-128-gcm"
	AES256GCM Cipher = "aes-256-gcm"
)

// ParseCipher parses a cipher name (any case), as APP_CIPHER holds it.
func ParseCipher(name string) (Cipher, error) {
	switch c := Cipher(strings.ToLower(name)); c {
	case AES128CBC, AES256CBC, AES128GCM, AES256GCM:
		return c, nil
	}
	return "", gateway.ErrConfig("the cipher `%s` isn't supported; supported ciphers are: aes-128-cbc, aes-256-cbc, aes-128-gcm, aes-256-gcm", name)
}

// KeySize is the cipher's key length in bytes.
func (c Cipher) KeySize() int {
	if c == AES128CBC || c == AES128GCM {
		return 16
	}
	return 32
}

func (c Cipher) isAEAD() bool { return c == AES128GCM || c == AES256GCM }

func (c Cipher) ivSize() int {
	if c.isAEAD() {
		return 12
	}
	return 16
}

func (c Cipher) parseKey(key string) ([]byte, error) {
	raw := []byte(key)
	if encoded, ok := strings.CutPrefix(key, "base64:"); ok {
		decoded, err := base64.StdEncoding.Strict().DecodeString(encoded)
		if err != nil || strings.ContainsAny(encoded, "\r\n") {
			return nil, fmt.Errorf("the application encryption key isn't valid base64")
		}
		raw = decoded
	}
	if len(raw) != c.KeySize() {
		return nil, fmt.Errorf("the application encryption key is %d bytes, but %s needs %d", len(raw), strings.ToUpper(string(c)), c.KeySize())
	}
	return raw, nil
}

// Crypt decrypts (and encrypts) values the way Laravel's Crypt facade does.
//
// Crypt::encrypt($value) serializes the value with PHP's serialize() and encrypts it with the
// application key: AES-256-CBC (or the configured cipher) with a random IV, a SHA-256 HMAC over
// base64(iv) . base64(ciphertext), and the envelope base64(json({"iv", "value", "mac", "tag"})).
// Crypt::encryptString($value) skips the serialization. spatie/laravel-settings stores encrypted
// properties with Crypt::encrypt.
//
// Decryption tries the current key first and then each previous key (key rotation); encryption
// always uses the current key.
type Crypt struct {
	keys   [][]byte
	cipher Cipher
}

// NewCrypt is a Crypt with key (base64:… as in APP_KEY, or the raw key bytes) and AES-256-CBC,
// Laravel's default cipher. previous are older keys still accepted for decryption.
//
// A key of the wrong size or with bad base64 is a config error.
func NewCrypt(key string, previous ...string) (*Crypt, error) {
	return NewCryptWithCipher(key, AES256CBC, previous...)
}

// NewCryptWithCipher is a Crypt with key, cipher and previous keys.
func NewCryptWithCipher(key string, c Cipher, previous ...string) (*Crypt, error) {
	c, err := ParseCipher(string(c))
	if err != nil {
		return nil, err
	}
	current, err := c.parseKey(key)
	if err != nil {
		return nil, gateway.ErrConfig("invalid encryption key: %s", err)
	}
	keys := [][]byte{current}
	for i, p := range previous {
		k, err := c.parseKey(p)
		if err != nil {
			return nil, gateway.ErrConfig("invalid encryption key: key %d of `APP_PREVIOUS_KEYS` isn't a valid %s key", i+1, strings.ToUpper(string(c)))
		}
		keys = append(keys, k)
	}
	return &Crypt{keys: keys, cipher: c}, nil
}

// CryptFromEnv is the application's Crypt: APP_KEY, APP_PREVIOUS_KEYS (comma-separated) and
// APP_CIPHER (default aes-256-cbc). No key is a config error.
func CryptFromEnv() (*Crypt, error) {
	key := os.Getenv("APP_KEY")
	if key == "" {
		return nil, gateway.ErrConfig("the application key can't be used: no application encryption key has been specified")
	}
	c := AES256CBC
	if name := strings.TrimSpace(os.Getenv("APP_CIPHER")); name != "" {
		parsed, err := ParseCipher(name)
		if err != nil {
			return nil, err
		}
		c = parsed
	}
	var previous []string
	for _, p := range strings.Split(os.Getenv("APP_PREVIOUS_KEYS"), ",") {
		if p = strings.TrimSpace(p); p != "" {
			previous = append(previous, p)
		}
	}
	return NewCryptWithCipher(key, c, previous...)
}

// GenerateKey is a new random key for c, as base64:….
func GenerateKey(c Cipher) string {
	key := make([]byte, c.KeySize())
	if _, err := rand.Read(key); err != nil {
		panic("couldn't generate an encryption key: " + err.Error())
	}
	return "base64:" + base64.StdEncoding.EncodeToString(key)
}

// Cipher is the cipher in use.
func (c *Crypt) Cipher() Cipher { return c.cipher }

// String names the cipher, never the keys.
func (c *Crypt) String() string { return "Crypt(" + strings.ToUpper(string(c.cipher)) + ")" }

// GoString hides the keys.
func (c *Crypt) GoString() string { return c.String() }

// Decrypt decrypts a Crypt::encrypt payload and unserializes the PHP value inside (see
// [Unserialize] for the Go types it returns).
//
// An invalid payload, one tampered with (bad MAC) or encrypted with another key, or one holding
// a PHP value other than a scalar or an array of scalars and arrays, is a config error.
func (c *Crypt) Decrypt(payload string) (any, error) {
	plain, err := c.DecryptString(payload)
	if err != nil {
		return nil, err
	}
	return Unserialize(plain)
}

// DecryptString decrypts a Crypt::encryptString payload. Errors as [Crypt.Decrypt].
func (c *Crypt) DecryptString(payload string) (string, error) {
	plain, err := c.decrypt(payload)
	if err != nil {
		return "", gateway.ErrConfig("cannot decrypt a value: %s", err)
	}
	return plain, nil
}

// Encrypt encrypts like Crypt::encrypt($value): see [Serialize] for the values it takes.
func (c *Crypt) Encrypt(value any) (string, error) {
	serialized, err := Serialize(value)
	if err != nil {
		return "", err
	}
	return c.EncryptString(serialized)
}

// EncryptString encrypts like Crypt::encryptString($value).
func (c *Crypt) EncryptString(value string) (string, error) {
	iv := make([]byte, c.cipher.ivSize())
	if _, err := rand.Read(iv); err != nil {
		return "", gateway.ErrConfig("cannot encrypt a value: %s", err)
	}
	key := c.keys[0]
	block, err := aes.NewCipher(key)
	if err != nil {
		return "", gateway.ErrConfig("cannot encrypt a value: %s", err)
	}
	var ciphertext, tag []byte
	if c.cipher.isAEAD() {
		gcm, err := cipher.NewGCM(block)
		if err != nil {
			return "", gateway.ErrConfig("cannot encrypt a value: %s", err)
		}
		sealed := gcm.Seal(nil, iv, []byte(value), nil)
		ciphertext, tag = sealed[:len(sealed)-gcm.Overhead()], sealed[len(sealed)-gcm.Overhead():]
	} else {
		pad := aes.BlockSize - len(value)%aes.BlockSize
		plain := append([]byte(value), bytes.Repeat([]byte{byte(pad)}, pad)...)
		ciphertext = make([]byte, len(plain))
		cipher.NewCBCEncrypter(block, iv).CryptBlocks(ciphertext, plain)
	}
	ivText := base64.StdEncoding.EncodeToString(iv)
	valueText := base64.StdEncoding.EncodeToString(ciphertext)
	mac := ""
	if !c.cipher.isAEAD() {
		mac = hex.EncodeToString(sign(key, ivText, valueText))
	}
	envelope, err := json.Marshal(struct {
		IV    string `json:"iv"`
		Value string `json:"value"`
		MAC   string `json:"mac"`
		Tag   string `json:"tag"`
	}{ivText, valueText, mac, base64.StdEncoding.EncodeToString(tag)})
	if err != nil {
		return "", gateway.ErrConfig("cannot encrypt a value: %s", err)
	}
	return base64.StdEncoding.EncodeToString(envelope), nil
}

// Laravel's own decrypt messages, kept word for word.

//lint:ignore ST1005 Laravel's message, verbatim
var errInvalidPayload = errors.New("The payload is invalid.")

//lint:ignore ST1005 Laravel's message, verbatim
var errInvalidMAC = errors.New("The MAC is invalid.")

//lint:ignore ST1005 Laravel's message, verbatim
var errFailed = errors.New("Could not decrypt the data.")

// strictBase64 decodes standard padded base64, refusing the line breaks Go's decoder skips.
func strictBase64(text string) ([]byte, bool) {
	if strings.ContainsAny(text, "\r\n") {
		return nil, false
	}
	out, err := base64.StdEncoding.Strict().DecodeString(text)
	return out, err == nil
}

type envelope struct {
	IV, Value, MAC, Tag string
}

// decodeEnvelope reads base64(json({"iv", "value", "mac", "tag"})): iv, value and mac are
// required strings, tag an optional one.
func decodeEnvelope(payload string) (*envelope, bool) {
	data, ok := strictBase64(strings.TrimSpace(payload))
	if !ok {
		return nil, false
	}
	var fields map[string]json.RawMessage
	if json.Unmarshal(data, &fields) != nil || fields == nil {
		return nil, false
	}
	str := func(name string, required bool) (string, bool) {
		raw, ok := fields[name]
		if !ok {
			return "", !required
		}
		var out string
		return out, json.Unmarshal(raw, &out) == nil && string(bytes.TrimSpace(raw)) != "null"
	}
	e := &envelope{}
	var okIV, okValue, okMAC, okTag bool
	e.IV, okIV = str("iv", true)
	e.Value, okValue = str("value", true)
	e.MAC, okMAC = str("mac", true)
	e.Tag, okTag = str("tag", false)
	if !okIV || !okValue || !okMAC || !okTag {
		return nil, false
	}
	return e, true
}

func sign(key []byte, parts ...string) []byte {
	m := hmac.New(sha256.New, key)
	for _, p := range parts {
		m.Write([]byte(p))
	}
	return m.Sum(nil)
}

func (c *Crypt) decrypt(payload string) (string, error) {
	e, ok := decodeEnvelope(payload)
	if !ok {
		return "", errInvalidPayload
	}
	iv, ok1 := strictBase64(e.IV)
	ciphertext, ok2 := strictBase64(e.Value)
	tag, ok3 := strictBase64(e.Tag)
	if !ok1 || !ok2 || !ok3 || len(iv) != c.cipher.ivSize() {
		return "", errInvalidPayload
	}
	var plain []byte
	if c.cipher.isAEAD() {
		if len(tag) != 16 {
			return "", errFailed
		}
		sealed := append(append([]byte{}, ciphertext...), tag...)
		opened := false
		for _, key := range c.keys {
			block, err := aes.NewCipher(key)
			if err != nil {
				continue
			}
			gcm, err := cipher.NewGCM(block)
			if err != nil {
				continue
			}
			if out, err := gcm.Open(nil, iv, sealed, nil); err == nil {
				plain, opened = out, true
				break
			}
		}
		if !opened {
			return "", errFailed
		}
	} else {
		if len(tag) != 0 {
			return "", errFailed
		}
		mac, err := hex.DecodeString(e.MAC)
		var key []byte
		if err == nil {
			for _, k := range c.keys {
				if hmac.Equal(sign(k, e.IV, e.Value), mac) {
					key = k
					break
				}
			}
		}
		if key == nil {
			return "", errInvalidMAC
		}
		out, ok := cbcDecrypt(key, iv, ciphertext)
		if !ok {
			return "", errFailed
		}
		plain = out
	}
	if !utf8.Valid(plain) {
		return "", errFailed
	}
	return string(plain), nil
}

// cbcDecrypt decrypts and removes PKCS#7 padding; false for a bad length or padding.
func cbcDecrypt(key, iv, ciphertext []byte) ([]byte, bool) {
	if len(ciphertext) == 0 || len(ciphertext)%aes.BlockSize != 0 {
		return nil, false
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, false
	}
	out := make([]byte, len(ciphertext))
	cipher.NewCBCDecrypter(block, iv).CryptBlocks(out, ciphertext)
	pad := int(out[len(out)-1])
	if pad == 0 || pad > aes.BlockSize {
		return nil, false
	}
	for _, b := range out[len(out)-pad:] {
		if int(b) != pad {
			return nil, false
		}
	}
	return out[:len(out)-pad], true
}
