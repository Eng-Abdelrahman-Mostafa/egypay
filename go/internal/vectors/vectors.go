// Package vectors runs egypay's language-neutral conformance vectors (spec/vectors) against
// the Go implementation: it loads the suites, dispatches each case by operation, compares the
// produced value with `expected` as JSON, and writes the report parity.py reads.
package vectors

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"unicode/utf8"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Repo is the repository root (the module lives in go/).
func Repo() string {
	_, file, _, _ := runtime.Caller(0)
	return filepath.Clean(filepath.Join(filepath.Dir(file), "..", "..", ".."))
}

// Case is one vector.
type Case struct {
	ID        string
	Operation string
	Profile   string
	Input     map[string]any
	Expected  any
	Suite     *Suite
}

// Suite is one vector file.
type Suite struct {
	Path      string
	Name      string
	Operation string
	Raw       map[string]any
	Cases     []*Case
}

// Load reads every suite under spec/vectors (skipping ._* files), sorted by path.
func Load() ([]*Suite, error) {
	root := filepath.Join(Repo(), "spec", "vectors")
	var paths []string
	err := filepath.WalkDir(root, func(path string, d os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if strings.HasPrefix(d.Name(), "._") {
			if d.IsDir() {
				return filepath.SkipDir
			}
			return nil
		}
		if !d.IsDir() && strings.HasSuffix(path, ".json") {
			paths = append(paths, path)
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	sort.Strings(paths)
	var out []*Suite
	for _, path := range paths {
		s, err := LoadFile(path)
		if err != nil {
			return nil, err
		}
		out = append(out, s)
	}
	return out, nil
}

// LoadFile reads one suite (a path relative to spec/vectors/egypay, or absolute).
func LoadFile(path string) (*Suite, error) {
	if !filepath.IsAbs(path) {
		path = filepath.Join(Repo(), "spec", "vectors", "egypay", path)
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	value, err := gateway.DecodeJSON(data)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	raw, _ := value.(map[string]any)
	s := &Suite{Path: path, Raw: raw}
	s.Name, _ = raw["suite"].(string)
	s.Operation, _ = raw["operation"].(string)
	profile, _ := raw["profile"].(string)
	cases, _ := raw["cases"].([]any)
	for _, c := range cases {
		m, _ := c.(map[string]any)
		vc := &Case{Suite: s, Profile: profile}
		vc.ID, _ = m["id"].(string)
		vc.Operation = s.Operation
		if op, ok := m["operation"].(string); ok {
			vc.Operation = op
		}
		if p, ok := m["profile"].(string); ok {
			vc.Profile = p
		}
		vc.Input, _ = m["input"].(map[string]any)
		if vc.Input == nil {
			vc.Input = map[string]any{}
		}
		vc.Expected = m["expected"]
		s.Cases = append(s.Cases, vc)
	}
	return s, nil
}

// ErrNotPorted is what a handler returns for a case whose subject (a driver) the Go port
// doesn't have yet: the case is skipped, neither passed nor failed.
var ErrNotPorted = errors.New("not ported yet")

// Handler runs a case's input and returns what `expected` must equal.
type Handler func(ctx context.Context, c *Case) (any, error)

// Handlers maps operations to handlers.
type Handlers map[string]Handler

// Merge adds other's handlers.
func (h Handlers) Merge(other Handlers) Handlers {
	for k, v := range other {
		h[k] = v
	}
	return h
}

// Operations lists the registered operations, sorted.
func (h Handlers) Operations() []string {
	out := make([]string, 0, len(h))
	for k := range h {
		out = append(out, k)
	}
	sort.Strings(out)
	return out
}

// Failure is a failed case.
type Failure struct {
	ID      string `json:"id"`
	Message string `json:"message"`
}

// Result is a run's outcome.
type Result struct {
	Passed []string
	Failed []Failure
}

// RunCase runs one case: an unknown operation, an error or a panic fails it.
func RunCase(ctx context.Context, handlers Handlers, c *Case) (failure string) {
	handler, ok := handlers[c.Operation]
	if !ok {
		return fmt.Sprintf("no operation `%s` in the Go dispatcher", c.Operation)
	}
	defer func() {
		if r := recover(); r != nil {
			buf := make([]byte, 4096)
			n := runtime.Stack(buf, false)
			failure = fmt.Sprintf("panicked: %v\n%s", r, buf[:n])
		}
	}()
	actual, err := handler(ctx, c)
	if errors.Is(err, ErrNotPorted) {
		return ErrNotPorted.Error()
	}
	if err != nil {
		return err.Error()
	}
	got := Normalize(actual)
	if diff := Diff(got, c.Expected); diff != "" {
		if dir := os.Getenv("EGYPAY_DUMP_DIR"); dir != "" {
			_ = WriteJSON(filepath.Join(dir, c.ID+".json"), map[string]any{"got": got, "expected": c.Expected})
		}
		return diff
	}
	return ""
}

// Run runs every case of suites with handlers.
func Run(ctx context.Context, handlers Handlers, suites []*Suite) Result {
	var r Result
	for _, s := range suites {
		for _, c := range s.Cases {
			if msg := RunCase(ctx, handlers, c); msg != "" {
				r.Failed = append(r.Failed, Failure{ID: c.ID, Message: msg})
			} else {
				r.Passed = append(r.Passed, c.ID)
			}
		}
	}
	return r
}

// Normalize turns any Go value into a generic JSON value.
func Normalize(value any) any { return gateway.ToValue(value) }

// Diff compares two generic JSON values (numbers by value); "" when equal.
func Diff(actual, expected any) string {
	if Equal(actual, expected) {
		return ""
	}
	return fmt.Sprintf("expected %s\n     got %s", gateway.MustJSON(expected), gateway.MustJSON(actual))
}

// Equal compares JSON values: object key order is irrelevant, arrays are ordered, numbers
// compare by value.
func Equal(a, b any) bool {
	switch x := a.(type) {
	case map[string]any:
		y, ok := b.(map[string]any)
		if !ok || len(x) != len(y) {
			return false
		}
		for k, v := range x {
			w, ok := y[k]
			if !ok || !Equal(v, w) {
				return false
			}
		}
		return true
	case []any:
		y, ok := b.([]any)
		if !ok || len(x) != len(y) {
			return false
		}
		for i := range x {
			if !Equal(x[i], y[i]) {
				return false
			}
		}
		return true
	case json.Number:
		y, ok := b.(json.Number)
		if !ok {
			return false
		}
		r1, ok1 := new(big.Rat).SetString(x.String())
		r2, ok2 := new(big.Rat).SetString(y.String())
		return ok1 && ok2 && r1.Cmp(r2) == 0
	default:
		return a == b
	}
}

// ---- encodings ----

func isMoney(m map[string]any) bool {
	if len(m) != 2 {
		return false
	}
	_, hasMinor := m["minor"]
	_, isText := m["currency"].(string)
	return hasMinor && isText
}

// ToVector converts a Go result into the vector encoding: money minor as a decimal string, the
// redacted provider payloads (raw, raw_request, raw_response) dropped.
func ToVector(value any) any { return toVector(Normalize(value)) }

func toVector(value any) any {
	switch v := value.(type) {
	case map[string]any:
		for _, key := range []string{"raw", "raw_request", "raw_response"} {
			delete(v, key)
		}
		if isMoney(v) {
			if n, ok := v["minor"].(json.Number); ok {
				v["minor"] = n.String()
			}
			return v
		}
		for k, item := range v {
			v[k] = toVector(item)
		}
		return v
	case []any:
		for i := range v {
			v[i] = toVector(v[i])
		}
		return v
	}
	return value
}

// FromVector turns vector-encoded money back into numbers (for decoding into Go types).
func FromVector(value any) any {
	switch v := value.(type) {
	case map[string]any:
		out := make(map[string]any, len(v))
		if isMoney(v) {
			for k, item := range v {
				out[k] = item
			}
			if s, ok := v["minor"].(string); ok {
				out["minor"] = json.Number(s)
			}
			return out
		}
		for k, item := range v {
			out[k] = FromVector(item)
		}
		return out
	case []any:
		out := make([]any, len(v))
		for i := range v {
			out[i] = FromVector(v[i])
		}
		return out
	}
	return value
}

// Parse decodes a vector value into T.
func Parse[T any](value any) T {
	var out T
	if err := gateway.UnmarshalJSON(gateway.MustJSON(FromVector(value)), &out); err != nil {
		panic(fmt.Sprintf("%v: %s", err, gateway.MustJSON(value)))
	}
	return out
}

// ErrorJSON is {"error": code} plus missing, operation or status when they apply.
func ErrorJSON(err error) map[string]any {
	e := gateway.AsError(err)
	out := map[string]any{"error": e.CodeString()}
	switch e.Code {
	case gateway.CodeNotConfigured:
		out["missing"] = e.Missing
	case gateway.CodeUnsupported:
		out["operation"] = string(e.Operation)
	case gateway.CodeProvider:
		if e.Status != 0 {
			out["status"] = e.Status
		} else {
			out["status"] = nil
		}
	}
	return out
}

// ResultJSON is {"result": value} in the vector encoding or the error.
func ResultJSON(value any, err error) map[string]any {
	if err != nil {
		return ErrorJSON(err)
	}
	return map[string]any{"result": ToVector(value)}
}

// Bytes decodes {"utf8": …}, {"base64": …} or a bare base64 string.
func Bytes(value any) []byte {
	switch v := value.(type) {
	case string:
		b, err := base64.StdEncoding.DecodeString(v)
		if err != nil {
			panic(err)
		}
		return b
	case map[string]any:
		if s, ok := v["utf8"].(string); ok {
			return []byte(s)
		}
		if s, ok := v["base64"].(string); ok {
			b, err := base64.StdEncoding.DecodeString(s)
			if err != nil {
				panic(err)
			}
			return b
		}
	}
	panic(fmt.Sprintf("bytes need `utf8` or `base64`: %v", value))
}

// BytesJSON is utf8 when valid UTF-8, base64 otherwise.
func BytesJSON(b []byte) map[string]any {
	if utf8.Valid(b) {
		return map[string]any{"utf8": string(b)}
	}
	return map[string]any{"base64": base64.StdEncoding.EncodeToString(b)}
}

// Str is a string field.
func Str(m map[string]any, key string) string {
	s, ok := m[key].(string)
	if !ok {
		panic(fmt.Sprintf("`%s` is not a string in %s", key, gateway.MustJSON(m)))
	}
	return s
}

// OptStr is an optional string field.
func OptStr(m map[string]any, key string) (string, bool) {
	s, ok := m[key].(string)
	return s, ok
}

// Int is a decimal-string or number integer field.
func Int(m map[string]any, key string) int64 {
	switch v := m[key].(type) {
	case string:
		var n int64
		if _, err := fmt.Sscan(v, &n); err != nil {
			panic(fmt.Sprintf("%s: %s", key, v))
		}
		return n
	case json.Number:
		n, err := v.Int64()
		if err != nil {
			panic(err)
		}
		return n
	}
	panic(fmt.Sprintf("`%s` is not an integer: %v", key, m[key]))
}

// Obj is an object field.
func Obj(m map[string]any, key string) map[string]any {
	o, _ := m[key].(map[string]any)
	return o
}

// Money decodes a vector money value.
func Money(value any) gateway.Money { return Parse[gateway.Money](value) }

// MoneyJSON encodes money.
func MoneyJSON(m gateway.Money) map[string]any {
	return map[string]any{"minor": fmt.Sprint(m.Minor), "currency": string(m.Currency)}
}

// Report is the conformance report.
type Report struct {
	Impl        string    `json:"impl"`
	ImplVersion string    `json:"impl_version"`
	Spec        string    `json:"spec"`
	Operations  []string  `json:"operations"`
	Passed      []string  `json:"passed"`
	Failed      []Failure `json:"failed"`
}

// SpecVersion is spec/SPEC_VERSION.
func SpecVersion() string {
	b, _ := os.ReadFile(filepath.Join(Repo(), "spec", "SPEC_VERSION"))
	return strings.TrimSpace(string(b))
}

// WriteJSON writes value as indented JSON, creating the directory.
func WriteJSON(path string, value any) error {
	data, err := json.MarshalIndent(value, "", "  ")
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	return os.WriteFile(path, append(data, '\n'), 0o644)
}
