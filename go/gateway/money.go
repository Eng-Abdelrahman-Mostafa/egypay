package gateway

import (
	"encoding/json"
	"fmt"
	"math"
	"strconv"
	"strings"
)

// Currency is an upper-case ISO 4217 code.
type Currency string

// Common currencies.
const (
	EGP Currency = "EGP"
	USD Currency = "USD"
	EUR Currency = "EUR"
	SAR Currency = "SAR"
	AED Currency = "AED"
	KWD Currency = "KWD"
)

// ParseCurrency validates a code (three ASCII letters, any case) and upper-cases it.
func ParseCurrency(code string) (Currency, error) {
	trimmed := strings.TrimSpace(code)
	if len(trimmed) != 3 {
		return "", ErrInvalidRequest("`%s` is not an ISO 4217 currency code", code)
	}
	for i := 0; i < 3; i++ {
		c := trimmed[i]
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z') {
			return "", ErrInvalidRequest("`%s` is not an ISO 4217 currency code", code)
		}
	}
	return Currency(strings.ToUpper(trimmed)), nil
}

// Code is the three-letter code.
func (c Currency) Code() string { return string(c) }

// Exponent is the ISO 4217 minor-unit exponent.
func (c Currency) Exponent() int {
	switch c {
	case "BHD", "IQD", "JOD", "KWD", "LYD", "OMR", "TND":
		return 3
	case "BIF", "CLP", "DJF", "GNF", "ISK", "JPY", "KMF", "KRW", "PYG", "RWF",
		"UGX", "VND", "VUV", "XAF", "XOF", "XPF":
		return 0
	}
	return 2
}

var numerics = map[Currency]int{
	"EGP": 818, "USD": 840, "EUR": 978, "GBP": 826, "SAR": 682, "AED": 784,
	"KWD": 414, "QAR": 634, "OMR": 512, "BHD": 48, "JOD": 400,
}

// Numeric is the ISO 4217 numeric code, for the currencies egypay's providers use.
func (c Currency) Numeric() (int, bool) {
	n, ok := numerics[c]
	return n, ok
}

// CurrencyFromNumeric is the currency of an ISO 4217 numeric code.
func CurrencyFromNumeric(numeric int) (Currency, bool) {
	for c, n := range numerics {
		if n == numeric {
			return c, true
		}
	}
	return "", false
}

// UnmarshalJSON validates the code.
func (c *Currency) UnmarshalJSON(data []byte) error {
	var text string
	if err := UnmarshalJSON(data, &text); err != nil {
		return err
	}
	parsed, err := ParseCurrency(text)
	if err != nil {
		return err
	}
	*c = parsed
	return nil
}

// Money is an amount in minor units with its currency. Amounts are never floats.
type Money struct {
	Minor    int64    `json:"minor"`
	Currency Currency `json:"currency"`
}

// NewMoney is minor units of currency.
func NewMoney(minor int64, currency Currency) Money { return Money{Minor: minor, Currency: currency} }

// EGPMoney is piasters of EGP.
func EGPMoney(piasters int64) Money { return Money{Minor: piasters, Currency: EGP} }

// UnmarshalJSON reads {"minor": number or decimal string, "currency": code}.
func (m *Money) UnmarshalJSON(data []byte) error {
	var raw struct {
		Minor    json.RawMessage `json:"minor"`
		Currency Currency        `json:"currency"`
	}
	if err := UnmarshalJSON(data, &raw); err != nil {
		return err
	}
	text := strings.Trim(string(raw.Minor), `"`)
	minor, err := strconv.ParseInt(text, 10, 64)
	if err != nil {
		return fmt.Errorf("money minor %s: %w", raw.Minor, err)
	}
	m.Minor, m.Currency = minor, raw.Currency
	return nil
}

// MoneyFromDecimal parses a decimal major-unit amount without rounding: more fraction digits
// than the currency's exponent is invalid_request.
func MoneyFromDecimal(amount string, currency Currency) (Money, error) {
	invalid := ErrInvalidRequest("`%s` is not a valid %s amount", amount, currency)
	text := strings.TrimSpace(amount)
	negative := false
	if rest, ok := strings.CutPrefix(text, "-"); ok {
		negative, text = true, rest
	}
	whole, fraction, _ := strings.Cut(text, ".")
	if whole == "" && fraction == "" || !digits(whole) || !digits(fraction) {
		return Money{}, invalid
	}
	exponent := currency.Exponent()
	trimmed := strings.TrimRight(fraction, "0")
	if len(trimmed) > exponent {
		return Money{}, invalid
	}
	padded := trimmed + strings.Repeat("0", exponent-len(trimmed))
	var w, f int64
	var err error
	if whole != "" {
		if w, err = strconv.ParseInt(whole, 10, 64); err != nil {
			return Money{}, invalid
		}
	}
	if padded != "" {
		if f, err = strconv.ParseInt(padded, 10, 64); err != nil {
			return Money{}, invalid
		}
	}
	scale := pow10(exponent)
	if w > (math.MaxInt64-f)/scale {
		return Money{}, invalid
	}
	minor := w*scale + f
	if negative {
		minor = -minor
	}
	return Money{Minor: minor, Currency: currency}, nil
}

// MoneyFromJSONMajor parses a JSON decimal string or number of major units.
func MoneyFromJSONMajor(value any, currency Currency) (Money, error) {
	switch v := value.(type) {
	case string:
		return MoneyFromDecimal(v, currency)
	case json.Number:
		return MoneyFromDecimal(v.String(), currency)
	case float64:
		return MoneyFromDecimal(strconv.FormatFloat(v, 'f', -1, 64), currency)
	case int64:
		return MoneyFromDecimal(strconv.FormatInt(v, 10), currency)
	case int:
		return MoneyFromDecimal(strconv.Itoa(v), currency)
	}
	return Money{}, ErrInvalidRequest("`%v` is not an amount", value)
}

func digits(text string) bool {
	for i := 0; i < len(text); i++ {
		if text[i] < '0' || text[i] > '9' {
			return false
		}
	}
	return true
}

func pow10(exponent int) int64 {
	out := int64(1)
	for range exponent {
		out *= 10
	}
	return out
}

// Decimal renders the amount with exactly the currency's exponent digits ("100.50").
func (m Money) Decimal() string {
	exponent := m.Currency.Exponent()
	sign := ""
	abs := uint64(m.Minor)
	if m.Minor < 0 {
		sign = "-"
		abs = uint64(-(m.Minor + 1)) + 1
	}
	if exponent == 0 {
		return sign + strconv.FormatUint(abs, 10)
	}
	scale := uint64(pow10(exponent))
	return fmt.Sprintf("%s%d.%0*d", sign, abs/scale, exponent, abs%scale)
}

// String is "100.50 EGP".
func (m Money) String() string { return m.Decimal() + " " + string(m.Currency) }

// IsZero reports a zero amount.
func (m Money) IsZero() bool { return m.Minor == 0 }

// Add adds two amounts of the same currency.
func (m Money) Add(other Money) (Money, error) {
	if m.Currency != other.Currency {
		return Money{}, ErrInvalidRequest("cannot combine %s with %s", m.Currency, other.Currency)
	}
	sum := m.Minor + other.Minor
	if (other.Minor > 0 && sum < m.Minor) || (other.Minor < 0 && sum > m.Minor) {
		return Money{}, ErrInvalidRequest("amount overflow")
	}
	return Money{Minor: sum, Currency: m.Currency}, nil
}

// Sub subtracts an amount of the same currency.
func (m Money) Sub(other Money) (Money, error) {
	return m.Add(Money{Minor: -other.Minor, Currency: other.Currency})
}
