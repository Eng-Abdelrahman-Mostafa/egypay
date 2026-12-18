package settings

import (
	"fmt"
	"math"
	"sort"
	"strconv"
	"strings"
	"unicode/utf8"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Serialize serializes a value as PHP's serialize() would: strings (s:<bytes>:"…";), integers,
// floats, booleans, null and arrays.
//
// It takes nil, bool, string, json.Number, the integer and float kinds, []any (a list),
// *Map (keys in order) and map[string]any (keys sorted, as Go maps have no order). A JSON number
// is an integer when it is a whole number in the signed 64-bit range, a float otherwise. Any
// other value, NaN or an infinity is a config error.
func Serialize(value any) (string, error) {
	var b strings.Builder
	if err := serializeInto(&b, value); err != nil {
		return "", err
	}
	return b.String(), nil
}

func serializeInto(b *strings.Builder, value any) error {
	switch v := value.(type) {
	case nil:
		b.WriteString("N;")
	case bool:
		if v {
			b.WriteString("b:1;")
		} else {
			b.WriteString("b:0;")
		}
	case string:
		serializeString(b, v)
	case []any:
		fmt.Fprintf(b, "a:%d:{", len(v))
		for i, item := range v {
			fmt.Fprintf(b, "i:%d;", i)
			if err := serializeInto(b, item); err != nil {
				return err
			}
		}
		b.WriteByte('}')
	case *Map:
		fmt.Fprintf(b, "a:%d:{", v.Len())
		for _, key := range v.keys {
			serializeString(b, key)
			if err := serializeInto(b, v.values[key]); err != nil {
				return err
			}
		}
		b.WriteByte('}')
	case map[string]any:
		m := NewMap()
		keys := make([]string, 0, len(v))
		for key := range v {
			keys = append(keys, key)
		}
		sort.Strings(keys)
		for _, key := range keys {
			m.Set(key, v[key])
		}
		return serializeInto(b, m)
	default:
		n, ok := numberOf(value)
		if !ok {
			return gateway.ErrConfig("a %T can't be serialized", value)
		}
		if n.invalid {
			return gateway.ErrConfig("%v can't be serialized", value)
		}
		if n.isInt {
			fmt.Fprintf(b, "i:%d;", n.i)
		} else {
			b.WriteString("d:" + strconv.FormatFloat(n.f, 'f', -1, 64) + ";")
		}
	}
	return nil
}

func serializeString(b *strings.Builder, s string) {
	fmt.Fprintf(b, "s:%d:\"%s\";", len(s), s)
}

// Unserialize unserializes a PHP serialize() string holding a scalar or an array of scalars and
// arrays. It returns nil, bool, int64, float64, string, []any for an array whose keys are 0..n-1
// in order, and *Map for any other array (keys as text, in order).
//
// Objects (O:, C:) and references are refused: unserializing them is how PHP object injection
// works, and a settings value never needs one. Malformed input, trailing bytes, invalid UTF-8 or
// arrays nested deeper than 32 are config errors as well.
func Unserialize(input string) (any, error) {
	p := &phpParser{bytes: input}
	value, err := p.value()
	if err != nil {
		return nil, err
	}
	if p.at != len(p.bytes) {
		return nil, p.error("trailing data")
	}
	return value, nil
}

type phpParser struct {
	bytes string
	at    int
	depth int
}

func (p *phpParser) error(what string) error {
	return gateway.ErrConfig("invalid PHP serialized value at byte %d: %s", p.at, what)
}

func (p *phpParser) expect(c byte) error {
	if p.at < len(p.bytes) && p.bytes[p.at] == c {
		p.at++
		return nil
	}
	return p.error(fmt.Sprintf("expected `%c`", c))
}

func (p *phpParser) until(end byte) (string, error) {
	start := p.at
	i := strings.IndexByte(p.bytes[start:], end)
	if i < 0 {
		return "", p.error(fmt.Sprintf("missing `%c`", end))
	}
	p.at = start + i + 1
	text := p.bytes[start : start+i]
	if !utf8.ValidString(text) {
		return "", p.error("not UTF-8")
	}
	return text, nil
}

func (p *phpParser) integer(end byte) (int64, error) {
	text, err := p.until(end)
	if err != nil {
		return 0, err
	}
	n, err := strconv.ParseInt(text, 10, 64)
	if err != nil {
		return 0, p.error(fmt.Sprintf("`%s` is not an integer", text))
	}
	return n, nil
}

// parseFloat accepts what a decimal float parser does (digits, a point, an exponent, inf, nan),
// not Go's hexadecimal or underscore forms.
func parseFloat(text string) (float64, bool) {
	if strings.ContainsAny(text, "_xXpP") {
		return 0, false
	}
	f, err := strconv.ParseFloat(text, 64)
	if err != nil && !isRangeErr(err) {
		return 0, false
	}
	return f, true
}

func (p *phpParser) value() (any, error) {
	if p.at >= len(p.bytes) {
		return nil, p.error("unexpected end")
	}
	tag := p.bytes[p.at]
	p.at++
	switch tag {
	case 'N':
		if err := p.expect(';'); err != nil {
			return nil, err
		}
		return nil, nil
	case 'b':
		if err := p.expect(':'); err != nil {
			return nil, err
		}
		n, err := p.integer(';')
		if err != nil {
			return nil, err
		}
		switch n {
		case 0:
			return false, nil
		case 1:
			return true, nil
		}
		return nil, p.error("a boolean is 0 or 1")
	case 'i':
		if err := p.expect(':'); err != nil {
			return nil, err
		}
		return p.integer(';')
	case 'd':
		if err := p.expect(':'); err != nil {
			return nil, err
		}
		text, err := p.until(';')
		if err != nil {
			return nil, err
		}
		f, ok := parseFloat(text)
		if !ok {
			return nil, p.error(fmt.Sprintf("`%s` is not a float", text))
		}
		if math.IsInf(f, 0) || math.IsNaN(f) {
			return nil, p.error("a float that JSON can't hold")
		}
		return f, nil
	case 's':
		if err := p.expect(':'); err != nil {
			return nil, err
		}
		length, err := p.integer(':')
		if err != nil {
			return nil, err
		}
		if length < 0 {
			return nil, p.error("negative string length")
		}
		if err := p.expect('"'); err != nil {
			return nil, err
		}
		if length > int64(len(p.bytes)-p.at) {
			return nil, p.error("string longer than the input")
		}
		end := p.at + int(length)
		text := p.bytes[p.at:end]
		if !utf8.ValidString(text) {
			return nil, p.error("string is not UTF-8")
		}
		p.at = end
		if err := p.expect('"'); err != nil {
			return nil, err
		}
		if err := p.expect(';'); err != nil {
			return nil, err
		}
		return text, nil
	case 'a':
		p.depth++
		if p.depth > 32 {
			return nil, p.error("nested too deeply")
		}
		if err := p.expect(':'); err != nil {
			return nil, err
		}
		count, err := p.integer(':')
		if err != nil {
			return nil, err
		}
		if count < 0 {
			return nil, p.error("negative array length")
		}
		if err := p.expect('{'); err != nil {
			return nil, err
		}
		type entry struct {
			key   string
			value any
		}
		var entries []entry
		for i := int64(0); i < count; i++ {
			k, err := p.value()
			if err != nil {
				return nil, err
			}
			var key string
			switch kv := k.(type) {
			case int64:
				key = strconv.FormatInt(kv, 10)
			case float64:
				key = formatFloat(kv)
			case string:
				key = kv
			default:
				return nil, p.error("array keys are integers or strings")
			}
			value, err := p.value()
			if err != nil {
				return nil, err
			}
			entries = append(entries, entry{key, value})
		}
		if err := p.expect('}'); err != nil {
			return nil, err
		}
		p.depth--
		isList := true
		for i, e := range entries {
			if e.key != strconv.Itoa(i) {
				isList = false
				break
			}
		}
		if isList {
			list := make([]any, 0, len(entries))
			for _, e := range entries {
				list = append(list, e.value)
			}
			return list, nil
		}
		// A repeated key keeps its first position and its last value.
		m := NewMap()
		for _, e := range entries {
			m.Set(e.key, e.value)
		}
		return m, nil
	case 'O', 'C', 'r', 'R', 'E':
		return nil, p.error("objects and references are refused")
	}
	return nil, p.error(fmt.Sprintf("unknown type `%c`", tag))
}
