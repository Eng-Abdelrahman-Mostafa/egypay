package gateway

import (
	"bytes"
	"encoding/json"
	"math"
	"strconv"
	"strings"
)

// DecodeJSON decodes JSON into a generic value keeping numbers exact (json.Number).
func DecodeJSON(data []byte) (any, error) {
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	var out any
	if err := dec.Decode(&out); err != nil {
		return nil, err
	}
	if dec.More() {
		return nil, &json.SyntaxError{Offset: dec.InputOffset()}
	}
	return out, nil
}

// MustJSON is the compact JSON of a value: map keys sorted, no HTML escaping, numbers as given
// (the same bytes serde_json writes for a BTreeMap value).
func MustJSON(value any) []byte {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(value); err != nil {
		panic(err)
	}
	return bytes.TrimSuffix(buf.Bytes(), []byte("\n"))
}

// ToValue converts any JSON-serializable Go value into a generic JSON value (maps, slices,
// json.Number, strings, bools, nil).
func ToValue(value any) any {
	out, err := DecodeJSON(MustJSON(value))
	if err != nil {
		panic(err)
	}
	return out
}

// Pointer resolves a JSON pointer ("/a/0/b") in a generic value.
func Pointer(value any, pointer string) (any, bool) {
	if pointer == "" {
		return value, true
	}
	if !strings.HasPrefix(pointer, "/") {
		return nil, false
	}
	current := value
	for _, token := range strings.Split(pointer[1:], "/") {
		token = strings.ReplaceAll(strings.ReplaceAll(token, "~1", "/"), "~0", "~")
		switch v := current.(type) {
		case map[string]any:
			next, ok := v[token]
			if !ok {
				return nil, false
			}
			current = next
		case []any:
			i, err := strconv.Atoi(token)
			if err != nil || i < 0 || i >= len(v) || (len(token) > 1 && token[0] == '0') {
				return nil, false
			}
			current = v[i]
		default:
			return nil, false
		}
	}
	return current, true
}

// Text is the value at pointer as text: a non-empty string, a number or a boolean.
func Text(value any, pointer string) (string, bool) {
	v, ok := Pointer(value, pointer)
	if !ok {
		return "", false
	}
	switch t := v.(type) {
	case string:
		return t, t != ""
	case json.Number:
		return NumberText(t), true
	case float64:
		return strconv.FormatFloat(t, 'f', -1, 64), true
	case bool:
		return strconv.FormatBool(t), true
	}
	return "", false
}

// FirstText is the first pointer with text.
func FirstText(value any, pointers ...string) (string, bool) {
	for _, p := range pointers {
		if t, ok := Text(value, p); ok {
			return t, true
		}
	}
	return "", false
}

// ValueText is a JSON value as the text providers sign: strings bare, null empty, others as
// compact JSON.
func ValueText(value any) string {
	switch v := value.(type) {
	case string:
		return v
	case nil:
		return ""
	case json.Number:
		return NumberText(v)
	}
	return string(MustJSON(value))
}

// NumberText is a JSON number as the reference implementation prints it: integers as written,
// other numbers as the shortest float that round-trips, integral floats with a trailing ".0".
func NumberText(n json.Number) string {
	text := n.String()
	if _, err := strconv.ParseInt(text, 10, 64); err == nil {
		return text
	}
	if _, err := strconv.ParseUint(text, 10, 64); err == nil {
		return text
	}
	f, err := strconv.ParseFloat(text, 64)
	if err != nil {
		return text
	}
	abs := math.Abs(f)
	if abs != 0 && (abs < 1e-5 || abs >= 1e16) {
		out := strconv.FormatFloat(f, 'e', -1, 64)
		return strings.Replace(strings.Replace(out, "e+", "e", 1), "e-0", "e-", 1)
	}
	out := strconv.FormatFloat(f, 'f', -1, 64)
	if !strings.ContainsAny(out, ".") {
		out += ".0"
	}
	return out
}

// Ptr returns a pointer to v.
func Ptr[T any](v T) *T { return &v }

// StrPtr is a pointer to s, or nil when s is empty.
func StrPtr(s string) *string {
	if s == "" {
		return nil
	}
	return &s
}

// UnmarshalJSON decodes data into v keeping numbers inside `any` values exact (json.Number).
func UnmarshalJSON(data []byte, v any) error {
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	return dec.Decode(v)
}
