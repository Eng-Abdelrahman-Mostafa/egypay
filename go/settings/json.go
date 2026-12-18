package settings

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"sort"
	"strconv"
	"strings"
	"unicode/utf8"
)

// Map is an ordered string-keyed map: a PHP array that isn't a list, or a JSON object whose key
// order matters (PHP arrays keep insertion order, and so does [Serialize] for a *Map).
type Map struct {
	keys   []string
	values map[string]any
}

// NewMap is an empty map.
func NewMap() *Map { return &Map{values: map[string]any{}} }

// Set sets key to value; a new key goes last, an existing one keeps its position.
func (m *Map) Set(key string, value any) {
	if m.values == nil {
		m.values = map[string]any{}
	}
	if _, ok := m.values[key]; !ok {
		m.keys = append(m.keys, key)
	}
	m.values[key] = value
}

// Get returns key's value.
func (m *Map) Get(key string) (any, bool) {
	v, ok := m.values[key]
	return v, ok
}

// Keys are the keys in order.
func (m *Map) Keys() []string { return append([]string(nil), m.keys...) }

// Len is the number of entries.
func (m *Map) Len() int { return len(m.keys) }

// MarshalJSON writes a JSON object in key order.
func (m *Map) MarshalJSON() ([]byte, error) {
	var buf bytes.Buffer
	if err := writeJSON(&buf, m); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

// DecodeJSON decodes JSON text keeping object key order: objects become *Map, arrays []any,
// numbers json.Number, plus strings, booleans and nil. Trailing data is an error.
func DecodeJSON(data []byte) (any, error) {
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	value, err := decodeValue(dec)
	if err != nil {
		return nil, err
	}
	if _, err := dec.Token(); err != io.EOF {
		return nil, fmt.Errorf("trailing data after the JSON value")
	}
	return value, nil
}

func decodeValue(dec *json.Decoder) (any, error) {
	tok, err := dec.Token()
	if err != nil {
		return nil, err
	}
	switch t := tok.(type) {
	case json.Delim:
		switch t {
		case '{':
			m := NewMap()
			for dec.More() {
				keyTok, err := dec.Token()
				if err != nil {
					return nil, err
				}
				key, _ := keyTok.(string)
				value, err := decodeValue(dec)
				if err != nil {
					return nil, err
				}
				m.Set(key, value)
			}
			if _, err := dec.Token(); err != nil {
				return nil, err
			}
			return m, nil
		case '[':
			list := []any{}
			for dec.More() {
				value, err := decodeValue(dec)
				if err != nil {
					return nil, err
				}
				list = append(list, value)
			}
			if _, err := dec.Token(); err != nil {
				return nil, err
			}
			return list, nil
		}
		return nil, fmt.Errorf("unexpected %v", t)
	default:
		return tok, nil
	}
}

// number is a JSON number classified as a JSON parser that keeps integers exact sees it: a
// signed or unsigned 64-bit integer, else a float.
type number struct {
	isInt   bool
	isUint  bool
	i       int64
	u       uint64
	f       float64
	invalid bool
}

func classify(text string) number {
	if !strings.ContainsAny(text, ".eE") {
		if text == "-0" {
			// A negative zero has no integer form; JSON parsers keep it as a float.
			return number{f: math.Copysign(0, -1)}
		}
		if i, err := strconv.ParseInt(text, 10, 64); err == nil {
			return number{isInt: true, i: i}
		}
		if u, err := strconv.ParseUint(text, 10, 64); err == nil {
			return number{isUint: true, u: u, f: float64(u)}
		}
	}
	f, err := strconv.ParseFloat(text, 64)
	if err != nil && !isRangeErr(err) || math.IsInf(f, 0) || math.IsNaN(f) {
		return number{invalid: true}
	}
	return number{f: f}
}

func isRangeErr(err error) bool {
	ne, ok := err.(*strconv.NumError)
	return ok && ne.Err == strconv.ErrRange
}

// numberOf reads a Go number (json.Number or a numeric kind); ok is false for non-numbers.
func numberOf(value any) (number, bool) {
	switch v := value.(type) {
	case json.Number:
		return classify(v.String()), true
	case int:
		return number{isInt: true, i: int64(v)}, true
	case int8:
		return number{isInt: true, i: int64(v)}, true
	case int16:
		return number{isInt: true, i: int64(v)}, true
	case int32:
		return number{isInt: true, i: int64(v)}, true
	case int64:
		return number{isInt: true, i: v}, true
	case uint:
		return numberOf(json.Number(strconv.FormatUint(uint64(v), 10)))
	case uint8:
		return number{isInt: true, i: int64(v)}, true
	case uint16:
		return number{isInt: true, i: int64(v)}, true
	case uint32:
		return number{isInt: true, i: int64(v)}, true
	case uint64:
		return numberOf(json.Number(strconv.FormatUint(v, 10)))
	case float32:
		return floatNumber(float64(v)), true
	case float64:
		return floatNumber(v), true
	}
	return number{}, false
}

func floatNumber(f float64) number {
	if math.IsInf(f, 0) || math.IsNaN(f) {
		return number{invalid: true}
	}
	return number{f: f}
}

// text is the number as JSON writes it: integers as they are, floats in their shortest form
// with a ".0" for whole values and an exponent outside 1e-5..1e16.
func (n number) text() string {
	switch {
	case n.isInt:
		return strconv.FormatInt(n.i, 10)
	case n.isUint:
		return strconv.FormatUint(n.u, 10)
	}
	return formatFloat(n.f)
}

// formatFloat formats a finite float the way the reference JSON encoder does: shortest digits,
// plain notation with ".0" for whole values below 1e16, a decimal fraction down to 1e-5, and
// scientific notation such as 1e16 or 1.5e-7 otherwise.
func formatFloat(f float64) string {
	if f == 0 {
		if math.Signbit(f) {
			return "-0.0"
		}
		return "0.0"
	}
	sign := ""
	if f < 0 {
		sign = "-"
		f = -f
	}
	sci := strconv.FormatFloat(f, 'e', -1, 64) // d.ddde±XX
	mantissa, expText, _ := strings.Cut(sci, "e")
	digits := strings.Replace(mantissa, ".", "", 1)
	exp, _ := strconv.Atoi(expText)
	length := len(digits)
	kk := exp + 1    // the decimal point's position after the first digit
	k := kk - length // the power of ten of the last digit
	var out string
	switch {
	case k >= 0 && kk <= 16:
		out = digits + strings.Repeat("0", k) + ".0"
	case kk > 0 && kk <= 16:
		out = digits[:kk] + "." + digits[kk:]
	case kk > -5 && kk <= 0:
		out = "0." + strings.Repeat("0", -kk) + digits
	case length == 1:
		out = digits + "e" + strconv.Itoa(kk-1)
	default:
		out = digits[:1] + "." + digits[1:] + "e" + strconv.Itoa(kk-1)
	}
	return sign + out
}

// jsonText is a value as compact JSON: object keys in order (sorted for a plain Go map), only
// quotes, backslashes and control characters escaped.
func jsonText(value any) (string, error) {
	var buf bytes.Buffer
	if err := writeJSON(&buf, value); err != nil {
		return "", err
	}
	return buf.String(), nil
}

func writeJSON(buf *bytes.Buffer, value any) error {
	switch v := value.(type) {
	case nil:
		buf.WriteString("null")
	case bool:
		buf.WriteString(strconv.FormatBool(v))
	case string:
		writeJSONString(buf, v)
	case []any:
		buf.WriteByte('[')
		for i, item := range v {
			if i > 0 {
				buf.WriteByte(',')
			}
			if err := writeJSON(buf, item); err != nil {
				return err
			}
		}
		buf.WriteByte(']')
	case *Map:
		buf.WriteByte('{')
		for i, key := range v.keys {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeJSONString(buf, key)
			buf.WriteByte(':')
			if err := writeJSON(buf, v.values[key]); err != nil {
				return err
			}
		}
		buf.WriteByte('}')
	case map[string]any:
		keys := make([]string, 0, len(v))
		for key := range v {
			keys = append(keys, key)
		}
		sort.Strings(keys)
		m := NewMap()
		for _, key := range keys {
			m.Set(key, v[key])
		}
		return writeJSON(buf, m)
	default:
		n, ok := numberOf(value)
		if !ok {
			return fmt.Errorf("a %T can't be written as JSON", value)
		}
		if n.invalid {
			return fmt.Errorf("%v isn't a JSON number", value)
		}
		buf.WriteString(n.text())
	}
	return nil
}

func writeJSONString(buf *bytes.Buffer, s string) {
	const hexDigits = "0123456789abcdef"
	buf.WriteByte('"')
	for i := 0; i < len(s); {
		r, size := utf8.DecodeRuneInString(s[i:])
		switch {
		case r == '"':
			buf.WriteString(`\"`)
		case r == '\\':
			buf.WriteString(`\\`)
		case r == '\n':
			buf.WriteString(`\n`)
		case r == '\r':
			buf.WriteString(`\r`)
		case r == '\t':
			buf.WriteString(`\t`)
		case r == '\b':
			buf.WriteString(`\b`)
		case r == '\f':
			buf.WriteString(`\f`)
		case r < 0x20:
			buf.WriteString(`\u00`)
			buf.WriteByte(hexDigits[r>>4])
			buf.WriteByte(hexDigits[r&0xF])
		default:
			buf.WriteString(s[i : i+size])
		}
		i += size
	}
	buf.WriteByte('"')
}
