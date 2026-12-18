package settings

import (
	"context"
	"encoding/json"
	"reflect"
	"strings"
	"testing"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

func TestPHPValuesRoundTrip(t *testing.T) {
	ordered := NewMap()
	ordered.Set("key", "v")
	ordered.Set("n", nil)
	for _, tc := range []struct {
		value      any
		serialized string
	}{
		{nil, "N;"},
		{true, "b:1;"},
		{false, "b:0;"},
		{int64(42), "i:42;"},
		{int64(-7), "i:-7;"},
		{"abc", `s:3:"abc";`},
		{"مرحبا", `s:10:"مرحبا";`},
		{`a"b;c`, `s:5:"a"b;c";`},
		{[]any{"x", int64(1)}, `a:2:{i:0;s:1:"x";i:1;i:1;}`},
		{ordered, `a:2:{s:3:"key";s:1:"v";s:1:"n";N;}`},
		{[]any{}, "a:0:{}"},
	} {
		got, err := Serialize(tc.value)
		if err != nil || got != tc.serialized {
			t.Errorf("Serialize(%#v) = %q, %v; want %q", tc.value, got, err, tc.serialized)
		}
		back, err := Unserialize(tc.serialized)
		if err != nil || !reflect.DeepEqual(back, tc.value) {
			t.Errorf("Unserialize(%q) = %#v, %v", tc.serialized, back, err)
		}
	}
	if v, err := Unserialize("d:1.5;"); err != nil || v != 1.5 {
		t.Errorf("d:1.5; = %v, %v", v, err)
	}
	for value, want := range map[string]string{"1.0": "d:1;", "1e2": "d:100;", "18446744073709551615": "d:18446744073709552000;", "-0": "d:-0;"} {
		if got, _ := Serialize(json.Number(value)); got != want {
			t.Errorf("Serialize(%s) = %s; want %s", value, got, want)
		}
	}
}

func TestMalformedAndDangerousInputIsRefused(t *testing.T) {
	for _, bad := range []string{
		"", `s:5:"abc";`, `s:3:"abc"`, "i:x;", "b:2;", "N;N;", `O:8:"stdClass":0:{}`,
		`C:3:"Foo":0:{}`, `a:1:{i:0;O:1:"X":0:{}}`, `s:-1:"";`, "a:1:{N;i:1;}", "d:0x1p4;", "d:inf;",
		"a:-1:{}",
	} {
		if _, err := Unserialize(bad); err == nil || gateway.AsError(err).Code != gateway.CodeConfig {
			t.Errorf("%q should be refused with config, got %v", bad, err)
		}
	}
	deep := strings.Repeat("a:1:{i:0;", 40) + "N;" + strings.Repeat("}", 40)
	if _, err := Unserialize(deep); err == nil {
		t.Error("deep nesting should be refused")
	}
}

func TestDuplicateAndNonListKeys(t *testing.T) {
	v, err := Unserialize(`a:2:{i:0;s:1:"a";i:0;s:1:"b";}`)
	if err != nil {
		t.Fatal(err)
	}
	m, ok := v.(*Map)
	if !ok || m.Len() != 1 {
		t.Fatalf("got %#v", v)
	}
	if got, _ := m.Get("0"); got != "b" {
		t.Errorf("last value wins, got %v", got)
	}
	v, _ = Unserialize(`a:2:{i:1;s:1:"a";i:0;s:1:"b";}`)
	if b, _ := json.Marshal(v); string(b) != `{"1":"a","0":"b"}` {
		t.Errorf("order kept: %s", b)
	}
}

func TestCryptRoundTripsRotatesAndRejectsTampering(t *testing.T) {
	key := GenerateKey(AES256CBC)
	crypt, err := NewCrypt(key)
	if err != nil {
		t.Fatal(err)
	}
	payload, err := crypt.Encrypt("sk_test_secret")
	if err != nil {
		t.Fatal(err)
	}
	if v, err := crypt.Decrypt(payload); err != nil || v != "sk_test_secret" {
		t.Fatalf("decrypt = %v, %v", v, err)
	}
	if !LooksEncrypted(payload) {
		t.Error("an envelope looks encrypted")
	}
	other, _ := NewCrypt(GenerateKey(AES256CBC))
	if _, err := other.Decrypt(payload); err == nil {
		t.Error("another key must fail")
	}
	rotated, err := NewCrypt(GenerateKey(AES256CBC), key)
	if err != nil {
		t.Fatal(err)
	}
	if v, err := rotated.Decrypt(payload); err != nil || v != "sk_test_secret" {
		t.Errorf("a previous key decrypts: %v, %v", v, err)
	}
	if upper, err := NewCryptWithCipher(GenerateKey(AES256GCM), Cipher("AES-256-GCM")); err != nil || upper.Cipher() != AES256GCM {
		t.Errorf("cipher names are case-insensitive: %v, %v", upper, err)
	}
	if _, err := NewCrypt("base64:short"); err == nil {
		t.Error("a short key is refused")
	}
	if !strings.Contains(crypt.String(), "AES-256-CBC") || strings.Contains(crypt.String(), key) {
		t.Errorf("String() = %s", crypt)
	}
	for _, c := range []Cipher{AES128CBC, AES128GCM, AES256GCM} {
		gc, err := NewCryptWithCipher(GenerateKey(c), c)
		if err != nil {
			t.Fatal(err)
		}
		for _, text := range []string{"plain", ""} {
			p, _ := gc.EncryptString(text)
			if v, err := gc.DecryptString(p); err != nil || v != text {
				t.Errorf("%s %q: %v, %v", c, text, v, err)
			}
		}
	}
}

func TestFormatFloat(t *testing.T) {
	for f, want := range map[float64]string{
		1: "1.0", 1.5: "1.5", 0.001: "0.001", 1e-5: "0.00001", 1e-6: "1e-6", 1e-7: "1e-7", 1.5e-7: "1.5e-7",
		1e15: "1000000000000000.0", 1e16: "1e16", 1.2345e20: "1.2345e20", -2.5: "-2.5", 123.456: "123.456",
	} {
		if got := formatFloat(f); got != want {
			t.Errorf("formatFloat(%v) = %s; want %s", f, got, want)
		}
	}
}

func TestCredentialsKeepOwnersApart(t *testing.T) {
	crypt, _ := NewCrypt(GenerateKey(AES256CBC))
	secret, _ := crypt.Encrypt("sk_central")
	tenant, _ := crypt.Encrypt("sk_tenant")
	central := gateway.CentralOwner
	seven := gateway.Owner("7")
	p := NewMemoryProvider().
		Set(central, "g", "merchant", Value{Value: "MID-1"}).
		Set(central, "g", "api_key", Value{Value: "pk"}).
		Set(central, "g", "secret", Value{Value: secret}).
		Set(central, "g", "hmac", Value{Value: "plain-hmac"}).
		Set(central, "g", "environment", Value{Value: "production"}).
		Set(central, "g", "active", Value{Value: true}).
		Set(seven, "g", "merchant", Value{Value: "MID-7"}).
		Set(seven, "g", "secret", Value{Value: tenant}).
		Set(seven, "g", "environment", Value{Value: "test"}).
		Set(seven, "g", "active", Value{Value: "0"})
	m := NewCredentialMap("g").Field("merchant_id", "merchant").Secret("api_key", "api_key").
		Encrypted("secret_key", "secret").MaybeEncrypted("hmac_secret", "hmac").
		ModeField("environment").EnabledField("active").Driver("kashier")
	creds := NewCredentials(p).Map("kashier", m).WithCrypt(crypt)
	base := BaseConfigs{"kashier": gateway.NewDriverConfig("kashier").Credential("secret_key", "from-env").Option("label", "Cards")}
	ctx := context.Background()

	c, err := creds.Read(ctx, central, "kashier", base)
	if err != nil {
		t.Fatal(err)
	}
	if c.Credentials["secret_key"] != "sk_central" || c.Credentials["hmac_secret"] != "plain-hmac" ||
		c.Options["merchant_id"] != "MID-1" || !c.Mode.IsLive() || c.Options["enabled"] != "true" || c.Options["label"] != "Cards" {
		t.Errorf("central: %+v", c)
	}
	c, _ = creds.Read(ctx, seven, "kashier", base)
	if c.Credentials["secret_key"] != "sk_tenant" || c.Credentials["api_key"] != "" || c.Mode.IsLive() || c.Options["enabled"] != "false" {
		t.Errorf("tenant: %+v", c)
	}
	c, _ = creds.Read(ctx, gateway.Owner("9"), "kashier", base)
	if _, ok := c.Credentials["secret_key"]; ok {
		t.Error("nothing stored, nothing inherited")
	}
	c, _ = creds.InheritCentral(true).Read(ctx, gateway.Owner("9"), "kashier", base)
	if c.Credentials["secret_key"] != "sk_central" {
		t.Error("inherited central")
	}
	c, _ = creds.Read(ctx, central, "paymob", base)
	if c.Name != "paymob" {
		t.Error("unmapped falls back to the base config")
	}
	if _, err := creds.UnmappedFromConfig(false).Read(ctx, central, "paymob", base); gateway.AsError(err).Code != gateway.CodeNotConfigured {
		t.Errorf("unmapped without fallback: %v", err)
	}
}

func TestSettingTextAndTruthy(t *testing.T) {
	m := NewMap()
	m.Set("b", json.Number("1.50"))
	m.Set("a", []any{"x<y", "\u2028"})
	for value, want := range map[any]string{json.Number("1.50"): "1.5", json.Number("10"): "10", int64(3): "3", false: "false"} {
		if got, _ := settingText(value); got != want {
			t.Errorf("settingText(%v) = %s; want %s", value, got, want)
		}
	}
	if got, _ := settingText(m); got != "{\"b\":1.5,\"a\":[\"x<y\",\"\u2028\"]}" {
		t.Errorf("settingText(map) = %s", got)
	}
	for value, want := range map[any]bool{json.Number("1"): true, json.Number("0"): false, json.Number("1.5"): false,
		" Off ": false, "yes": true, nil: false} {
		if truthy(value) != want {
			t.Errorf("truthy(%v) != %v", value, want)
		}
	}
}
