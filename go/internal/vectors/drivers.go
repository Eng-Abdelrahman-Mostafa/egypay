package vectors

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// GatewayOperations are the driver operations (spec/behaviour/operations.md).
var GatewayOperations = []string{
	"gateway.capabilities", "gateway.checkout", "gateway.inquire", "gateway.refund",
	"gateway.void", "gateway.capture", "gateway.cancel", "gateway.complete",
	"gateway.charge_saved", "gateway.provider_methods", "gateway.parse_webhook",
	"gateway.verify_webhook", "gateway.claims_webhook", "gateway.verify_return",
}

// Lookup finds a built-in driver by name.
type Lookup func(name string) (gateway.Gateway, bool)

// GatewayHandlers runs the driver operations with drivers from lookup.
func GatewayHandlers(lookup Lookup) Handlers {
	h := Handlers{}
	for _, op := range GatewayOperations {
		h[op] = func(ctx context.Context, c *Case) (any, error) {
			return ExecuteGateway(ctx, op, c.Input, lookup)
		}
	}
	return h
}

// Config decodes {"name", "driver", "mode", "credentials", "options"}.
func Config(value map[string]any) *gateway.DriverConfig {
	driver := Str(value, "driver")
	name, ok := value["name"].(string)
	if !ok {
		name = driver
	}
	config := gateway.NewDriverConfig(driver).Named(name)
	if value["mode"] == "live" {
		config.Mode = gateway.Live
	}
	for k, v := range Obj(value, "credentials") {
		config.Credential(k, v.(string))
	}
	for k, v := range Obj(value, "options") {
		config.Option(k, v.(string))
	}
	return config
}

// ConfigJSON encodes a config with its secrets exposed (test values).
func ConfigJSON(config *gateway.DriverConfig) map[string]any {
	credentials := map[string]any{}
	for k, v := range config.Credentials {
		credentials[k] = v.Expose()
	}
	options := map[string]any{}
	for k, v := range config.Options {
		options[k] = v
	}
	return map[string]any{"name": config.Name, "driver": config.Driver, "mode": string(config.Mode),
		"credentials": credentials, "options": options}
}

// Incoming decodes {"method", "headers", "query", "body"}.
func Incoming(value map[string]any) *gateway.IncomingRequest {
	var body []byte
	if b, ok := value["body"]; ok && b != nil {
		body = Bytes(b)
	}
	r := gateway.PostRequest(body)
	if m, ok := value["method"].(string); ok {
		r.Method = m
	}
	for k, v := range Obj(value, "headers") {
		r.WithHeader(k, v.(string))
	}
	if q, ok := value["query"].([]any); ok {
		for _, pair := range q {
			p := pair.([]any)
			r.WithQuery(p[0].(string), p[1].(string))
		}
	}
	return r
}

// IncomingJSON encodes a request.
func IncomingJSON(r *gateway.IncomingRequest) map[string]any {
	query := []any{}
	for _, p := range r.Query {
		query = append(query, []any{p.Name, p.Value})
	}
	headers := map[string]any{}
	for k, v := range r.Headers {
		headers[k] = v
	}
	return map[string]any{"method": r.Method, "headers": headers, "query": query, "body": BytesJSON(r.Body)}
}

// Fake answers provider requests from canned responses (first matching pattern wins; `*`
// matches any run of characters) and records them. A request that matches nothing fails.
type Fake struct {
	mu        sync.Mutex
	responses []fakeResponse
	sent      []*gateway.OutgoingRequest
}

type fakeResponse struct {
	pattern *regexp.Regexp
	status  int
	body    []byte
	fail    *gateway.TransportError
}

// NewFake reads `[{"pattern", "fixture" | "json", "status"?}]`.
func NewFake(responses any) *Fake {
	f := &Fake{}
	list, _ := responses.([]any)
	for _, item := range list {
		r := item.(map[string]any)
		var body []byte
		if path, ok := r["fixture"].(string); ok {
			data, err := os.ReadFile(filepath.Join(Repo(), "spec", "fixtures", path))
			if err != nil {
				panic(err)
			}
			v, err := gateway.DecodeJSON(data)
			if err != nil {
				panic(fmt.Sprintf("%s: %v", path, err))
			}
			body = gateway.MustJSON(v)
		} else {
			body = gateway.MustJSON(r["json"])
		}
		status := 200
		if s, ok := r["status"].(string); ok {
			fmt.Sscan(s, &status)
		}
		f.Respond(Str(r, "pattern"), status, body)
	}
	return f
}

// Pattern compiles a URL pattern: `*` is any run of characters, the rest literal, anchored.
func Pattern(pattern string) *regexp.Regexp {
	parts := strings.Split(pattern, "*")
	for i, p := range parts {
		parts[i] = regexp.QuoteMeta(p)
	}
	return regexp.MustCompile("^" + strings.Join(parts, ".*") + "$")
}

// Respond adds an answer.
func (f *Fake) Respond(pattern string, status int, body []byte) *Fake {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.responses = append(f.responses, fakeResponse{pattern: Pattern(pattern), status: status, body: body})
	return f
}

// Fail makes requests matching pattern fail without a response.
func (f *Fake) Fail(pattern string, err *gateway.TransportError) *Fake {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.responses = append(f.responses, fakeResponse{pattern: Pattern(pattern), fail: err})
	return f
}

// Send answers a request.
func (f *Fake) Send(_ context.Context, r *gateway.OutgoingRequest) (*gateway.TransportResponse, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.sent = append(f.sent, r)
	for _, resp := range f.responses {
		if resp.pattern.MatchString(r.URL) {
			if resp.fail != nil {
				return nil, resp.fail
			}
			return &gateway.TransportResponse{Status: resp.status, Body: resp.body}, nil
		}
	}
	return nil, &gateway.TransportError{Message: "stray request to " + r.URL + " (no fake answers it)"}
}

// Sent is every request sent, in order.
func (f *Fake) Sent() []*gateway.OutgoingRequest {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]*gateway.OutgoingRequest(nil), f.sent...)
}

var clientHeaders = []string{"user-agent", "content-length", "accept-encoding", "host"}

// SentJSON encodes a sent request: lower-case headers (client headers left out), JSON bodies as
// JSON, form bodies as ordered pairs, anything else as bytes.
func SentJSON(r *gateway.OutgoingRequest) map[string]any {
	headers := map[string]any{}
	for _, h := range r.Headers {
		name := strings.ToLower(h.Name)
		skip := false
		for _, c := range clientHeaders {
			skip = skip || c == name
		}
		if !skip {
			headers[name] = h.Value
		}
	}
	if r.ContentType != "" {
		headers["content-type"] = r.ContentType
	}
	out := map[string]any{"method": r.Method, "url": r.URL, "headers": headers}
	if len(r.Body) > 0 {
		ct, _ := headers["content-type"].(string)
		if v, err := gateway.DecodeJSON(r.Body); err == nil && strings.Contains(ct, "json") {
			out["body"] = map[string]any{"json": v}
		} else if strings.Contains(ct, "x-www-form-urlencoded") {
			pairs := []any{}
			for _, p := range gateway.ParseForm(string(r.Body)) {
				pairs = append(pairs, []any{p.Name, p.Value})
			}
			out["body"] = map[string]any{"form": pairs}
		} else {
			out["body"] = BytesJSON(r.Body)
		}
	}
	return out
}

// Capabilities is what a driver declares, in the vector encoding.
func Capabilities(g gateway.Gateway) map[string]any {
	keys := g.ConfigKeys()
	caps := Normalize(g.Capabilities()).(map[string]any)
	if cur, ok := caps["currencies"].(map[string]any); ok {
		for _, key := range []string{"minimums", "granularity"} {
			if m, ok := cur[key].(map[string]any); ok {
				for k, v := range m {
					m[k] = fmt.Sprint(v)
				}
			}
		}
	}
	ack := g.WebhookAck()
	nonNil := func(s []string) []string {
		if s == nil {
			return []string{}
		}
		return s
	}
	return map[string]any{
		"name":              g.Name(),
		"config_keys":       map[string]any{"secrets": nonNil(keys.Secrets), "options": nonNil(keys.Options), "required": nonNil(keys.Required)},
		"capabilities":      caps,
		"webhook_tolerance": fmt.Sprint(g.WebhookTolerance()),
		"webhook_ack":       map[string]any{"status": fmt.Sprint(ack.Status), "content_type": ack.ContentType, "body": ack.Body},
	}
}

// ExecuteGateway runs a driver operation on a case's input.
func ExecuteGateway(ctx context.Context, op string, input map[string]any, lookup Lookup) (any, error) {
	var names []string
	if d, ok := input["driver"].(string); ok {
		names = append(names, d)
	}
	if c, ok := input["config"].(map[string]any); ok {
		if d, ok := c["driver"].(string); ok {
			names = append(names, d)
		}
	}
	if list, ok := input["drivers"].([]any); ok {
		for _, d := range list {
			names = append(names, d.(string))
		}
	}
	for _, name := range names {
		if _, ok := lookup(name); !ok {
			return nil, ErrNotPorted
		}
	}
	find := func(name string) gateway.Gateway {
		g, ok := lookup(name)
		if !ok {
			panic("no built-in driver " + name)
		}
		return g
	}
	switch op {
	case "gateway.capabilities":
		return Capabilities(find(Str(input, "driver"))), nil
	case "gateway.claims_webhook":
		request := Incoming(Obj(input, "request"))
		claimed := []any{}
		for _, d := range input["drivers"].([]any) {
			if find(d.(string)).ClaimsWebhook(request) {
				claimed = append(claimed, d)
			}
		}
		return map[string]any{"claimed_by": claimed}, nil
	}
	if now, ok := input["now"].(string); ok {
		t, err := time.Parse(time.RFC3339, now)
		if err != nil {
			return nil, err
		}
		ctx = gateway.WithTime(ctx, t)
	}
	config := Config(Obj(input, "config"))
	g := find(config.Driver)
	switch op {
	case "gateway.parse_webhook":
		return ResultJSON(g.ParseWebhook(ctx, config, Incoming(Obj(input, "request")))), nil
	case "gateway.verify_webhook":
		keys := gateway.StaticKeyStore{}
		for url, path := range Obj(input, "certificates") {
			data, err := os.ReadFile(filepath.Join(Repo(), "spec", "fixtures", path.(string)))
			if err != nil {
				return nil, err
			}
			keys[url] = data
		}
		return ResultJSON(gateway.VerifyWebhook(ctx, g, config, Incoming(Obj(input, "request")), keys)), nil
	case "gateway.verify_return":
		return ResultJSON(g.VerifyReturn(ctx, config, Incoming(Obj(input, "request")))), nil
	}
	fake := NewFake(input["responses"])
	ctx = gateway.WithoutRetryWaits(gateway.WithTransport(ctx, fake))
	payment := func() *gateway.PaymentRef { p := Parse[gateway.PaymentRef](input["payment"]); return &p }
	var out map[string]any
	switch op {
	case "gateway.checkout":
		r := Parse[gateway.CheckoutRequest](input["request"])
		out = ResultJSON(g.Checkout(ctx, config, &r))
	case "gateway.inquire":
		out = ResultJSON(g.Inquire(ctx, config, payment()))
	case "gateway.refund":
		r := Parse[gateway.RefundRequest](input["refund"])
		out = ResultJSON(g.Refund(ctx, config, payment(), &r))
	case "gateway.void":
		out = ResultJSON(g.Void(ctx, config, payment()))
	case "gateway.capture":
		out = ResultJSON(g.Capture(ctx, config, payment(), Money(input["amount"])))
	case "gateway.cancel":
		out = ResultJSON(g.Cancel(ctx, config, payment()))
	case "gateway.complete":
		out = ResultJSON(g.Complete(ctx, config, payment()))
	case "gateway.charge_saved":
		r := Parse[gateway.CheckoutRequest](input["request"])
		card := Parse[gateway.CardToken](input["card"])
		out = ResultJSON(g.ChargeSaved(ctx, config, &r, &card))
	case "gateway.provider_methods":
		out = ResultJSON(g.ProviderMethods(ctx, config, Money(input["amount"])))
	default:
		return nil, fmt.Errorf("unknown operation %s", op)
	}
	requests := []any{}
	for _, r := range fake.Sent() {
		j := SentJSON(r)
		if strings.HasSuffix(j["url"].(string), "/v1/oauth2/token") {
			continue
		}
		requests = append(requests, j)
	}
	out["requests"] = requests
	return out, nil
}
