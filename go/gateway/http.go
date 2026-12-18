package gateway

import (
	"context"
	"errors"
	"fmt"
	"net"
	"strings"
	"sync"
	"time"

	"go.laravel.com/db"
	"go.laravel.com/httpclient"
)

// Header is one request header.
type Header struct{ Name, Value string }

// OutgoingRequest is a request a driver sends to its provider.
type OutgoingRequest struct {
	Method  string
	URL     string
	Headers []Header
	// Body and its content type (empty for none).
	Body        []byte
	ContentType string
	Timeout     time.Duration
}

// TransportResponse is the provider's raw answer.
type TransportResponse struct {
	Status int
	Body   []byte
}

// TransportError is a request that got no response.
type TransportError struct {
	Message string
	// Timeout: a timeout elapsed. Connected: a connection was established first (the provider
	// may have received the request).
	Timeout, Connected bool
}

func (e *TransportError) Error() string { return e.Message }

// Transport sends provider requests. The default sends through Laravel Go's HTTP client (the
// application's client and its test fakes when ctx carries the application).
type Transport interface {
	Send(ctx context.Context, request *OutgoingRequest) (*TransportResponse, error)
}

// TransportFunc adapts a function.
type TransportFunc func(ctx context.Context, request *OutgoingRequest) (*TransportResponse, error)

// Send calls f.
func (f TransportFunc) Send(ctx context.Context, request *OutgoingRequest) (*TransportResponse, error) {
	return f(ctx, request)
}

type transportKey struct{}
type timeoutKey struct{}
type noRetryWaitKey struct{}

// WithTransport sends the provider requests made with ctx through t (tests, custom clients).
func WithTransport(ctx context.Context, t Transport) context.Context {
	return context.WithValue(ctx, transportKey{}, t)
}

// WithHTTPTimeout sets the provider request timeout for calls made with ctx.
func WithHTTPTimeout(ctx context.Context, timeout time.Duration) context.Context {
	return context.WithValue(ctx, timeoutKey{}, timeout)
}

// WithoutRetryWaits makes read-only retries skip their backoff (tests).
func WithoutRetryWaits(ctx context.Context) context.Context {
	return context.WithValue(ctx, noRetryWaitKey{}, true)
}

var (
	standaloneOnce sync.Once
	standalone     *httpclient.Client
)

// LaravelTransport sends through go.laravel.com/httpclient.
type LaravelTransport struct{}

// Send sends the request with the application's client when ctx carries the application,
// else with a standalone client.
func (LaravelTransport) Send(ctx context.Context, request *OutgoingRequest) (*TransportResponse, error) {
	res, err := sendWithApp(ctx, request)
	if err != nil {
		var conn *httpclient.ConnectionError
		if errors.As(err, &conn) {
			return nil, &TransportError{Message: conn.Error(), Timeout: conn.Timeout(),
				Connected: !neverConnected(conn)}
		}
		return nil, &TransportError{Message: err.Error(), Connected: true}
	}
	return &TransportResponse{Status: res.Status, Body: res.Body}, nil
}

func neverConnected(err *httpclient.ConnectionError) bool {
	if err.Timeout() {
		return false
	}
	// The test fake's failed connection.
	if strings.HasSuffix(err.Error(), "the connection failed (faked)") {
		return true
	}
	var dns *net.DNSError
	if errors.As(err, &dns) {
		return true
	}
	var op *net.OpError
	if errors.As(err, &op) && op.Op == "dial" {
		return true
	}
	return false
}

func build(client *httpclient.Client, request *OutgoingRequest) *httpclient.Client {
	for _, h := range request.Headers {
		client = client.Header(h.Name, h.Value)
	}
	if request.Body != nil || request.ContentType != "" {
		client = client.Body(request.Body, request.ContentType)
	}
	if request.Timeout > 0 {
		client = client.Timeout(request.Timeout)
	}
	return client
}

func sendWithApp(ctx context.Context, request *OutgoingRequest) (res *httpclient.Response, err error) {
	func() {
		defer func() {
			if r := recover(); r != nil {
				if text, ok := r.(string); ok && strings.Contains(text, "needs the application's context") {
					res, err = nil, errNoApp
					return
				}
				panic(r)
			}
		}()
		res, err = build(httpclient.UserAgent("egypay/0.1"), request).Send(ctx, request.Method, request.URL)
	}()
	if errors.Is(err, errNoApp) {
		standaloneOnce.Do(func() { standalone = httpclient.New(httpclient.Options{UserAgent: "egypay/0.1"}) })
		return build(standalone, request).Send(ctx, request.Method, request.URL)
	}
	return res, err
}

var errNoApp = errors.New("no application")

// ProviderResponse is a provider's answer: its status, its body as JSON (or the text as a JSON
// string when it isn't JSON) and the text.
type ProviderResponse struct {
	Status int
	Body   any
	Text   string
}

// Successful reports a 2xx status.
func (r *ProviderResponse) Successful() bool { return r.Status >= 200 && r.Status < 300 }

// HTTP is a driver's provider client: every call has a timeout, only read-only calls are
// retried, errors are classified and redacted, and no call is made inside a database
// transaction (R52).
type HTTP struct {
	driver string
	config *DriverConfig
}

// NewHTTP is the client for config.
func NewHTTP(config *DriverConfig) *HTTP { return &HTTP{driver: config.Name, config: config} }

// Redact redacts a value with the config's secrets.
func (h *HTTP) Redact(value any) any { return RedactedValue(value, h.config.SecretValues()) }

// PostJSON posts value as JSON.
func (h *HTTP) PostJSON(ctx context.Context, url string, headers []Header, body any) (*ProviderResponse, error) {
	return h.Send(ctx, "POST", url, headers, MustJSON(body), "application/json", false)
}

// PostJSONReadOnly posts JSON for a read-only call (retried).
func (h *HTTP) PostJSONReadOnly(ctx context.Context, url string, headers []Header, body any) (*ProviderResponse, error) {
	return h.Send(ctx, "POST", url, headers, MustJSON(body), "application/json", true)
}

// PostRawJSON posts an exact JSON text (for signed bodies).
func (h *HTTP) PostRawJSON(ctx context.Context, url string, headers []Header, body string, readOnly bool) (*ProviderResponse, error) {
	return h.Send(ctx, "POST", url, headers, []byte(body), "application/json", readOnly)
}

// PutJSON puts value as JSON.
func (h *HTTP) PutJSON(ctx context.Context, url string, headers []Header, body any) (*ProviderResponse, error) {
	return h.Send(ctx, "PUT", url, headers, MustJSON(body), "application/json", false)
}

// PostForm posts ordered form pairs.
func (h *HTTP) PostForm(ctx context.Context, url string, headers []Header, form []QueryPair) (*ProviderResponse, error) {
	return h.Send(ctx, "POST", url, headers, []byte(EncodeForm(form)), "application/x-www-form-urlencoded", false)
}

// Get sends a read-only GET with query pairs (retried).
func (h *HTTP) Get(ctx context.Context, url string, headers []Header, query []QueryPair) (*ProviderResponse, error) {
	if len(query) > 0 {
		sep := "?"
		if strings.Contains(url, "?") {
			sep = "&"
		}
		url += sep + EncodeForm(query)
	}
	return h.Send(ctx, "GET", url, headers, nil, "", true)
}

// Send sends a request: accept JSON, the driver's headers, the body. Read-only requests are
// retried up to 3 times on connection errors and 5xx answers.
func (h *HTTP) Send(ctx context.Context, method, url string, headers []Header, body []byte, contentType string, readOnly bool) (*ProviderResponse, error) {
	if db.InTransaction(ctx) {
		return nil, ErrFramework("`%s`: a provider call was made inside a database transaction; call the provider outside it", h.driver)
	}
	timeout := 30 * time.Second
	if t, ok := ctx.Value(timeoutKey{}).(time.Duration); ok && t > 0 {
		timeout = t
	}
	all := append([]Header{{"Accept", "application/json"}}, headers...)
	request := &OutgoingRequest{Method: method, URL: url, Headers: all, Body: body,
		ContentType: contentType, Timeout: timeout}
	transport, ok := ctx.Value(transportKey{}).(Transport)
	if !ok {
		transport = LaravelTransport{}
	}
	secrets := h.config.SecretValues()
	attempts := 1
	if readOnly {
		attempts = 4
	}
	wait := 200 * time.Millisecond
	var lastErr error
	for attempt := 0; attempt < attempts; attempt++ {
		if attempt > 0 {
			if _, skip := ctx.Value(noRetryWaitKey{}).(bool); !skip {
				select {
				case <-ctx.Done():
					return nil, ErrHTTP(h.driver, ctx.Err().Error(), true, true)
				case <-time.After(wait):
				}
				wait *= 2
			}
		}
		res, err := transport.Send(ctx, request)
		if err != nil {
			var te *TransportError
			if !errors.As(err, &te) {
				te = &TransportError{Message: err.Error(), Connected: true}
			}
			lastErr = ErrHTTP(h.driver, RedactText(te.Message, secrets), te.Timeout, te.Connected)
			continue
		}
		out := convert(res)
		if readOnly && out.Status >= 500 && attempt+1 < attempts {
			lastErr = nil
			continue
		}
		return out, nil
	}
	return nil, lastErr
}

func convert(res *TransportResponse) *ProviderResponse {
	text := string(res.Body)
	body, err := DecodeJSON(res.Body)
	if err != nil {
		body = text
	}
	return &ProviderResponse{Status: res.Status, Body: body, Text: text}
}

// Extract reads a provider's error code and message from its answer.
type Extract func(body any) (code, message string)

// Ensure returns the response when it is 2xx, else the provider error.
func (h *HTTP) Ensure(response *ProviderResponse, extract Extract) (*ProviderResponse, error) {
	if response.Successful() {
		return response, nil
	}
	return nil, h.ProviderError(response, extract)
}

// ProviderError is the provider error for a refused answer (message redacted).
func (h *HTTP) ProviderError(response *ProviderResponse, extract Extract) error {
	var code, message string
	if extract != nil {
		code, message = extract(response.Body)
	}
	if message == "" {
		runes := []rune(response.Text)
		if len(runes) > 300 {
			runes = runes[:300]
		}
		message = string(runes)
		if message == "" {
			message = fmt.Sprintf("HTTP %d", response.Status)
		}
	}
	return ErrProvider(h.driver, response.Status, code, RedactText(message, h.config.SecretValues()))
}
