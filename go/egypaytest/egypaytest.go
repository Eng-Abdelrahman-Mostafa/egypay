// Package egypaytest helps test code that takes payments with egypay: a manager on a migrated
// database with the fake driver as the default gateway, an event recorder, a controllable clock
// and helpers to post webhooks and returns through the HTTP routes.
package egypaytest

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"reflect"
	"sync"
	"testing"
	"time"

	"go.laravel.com/db"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/testdb"
	"github.com/eng-abdelrahman-mostafa/egypay/go/migrations"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// Clock is a test clock: it stands still until moved.
type Clock struct {
	mu  sync.Mutex
	now time.Time
}

// NewClock is a clock at start.
func NewClock(start time.Time) *Clock { return &Clock{now: start.UTC()} }

// Now is the clock's time.
func (c *Clock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

// Advance moves the clock on by d.
func (c *Clock) Advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.now = c.now.Add(d)
}

// Set moves the clock to t.
func (c *Clock) Set(t time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.now = t.UTC()
}

// Context is ctx reading time from the clock.
func (c *Clock) Context(ctx context.Context) context.Context {
	return gateway.WithClock(ctx, c.Now)
}

// Recorder records the events egypay dispatches. It is a Dispatcher; Fail makes it fail events
// of a type, to test redelivery.
type Recorder struct {
	mu     sync.Mutex
	events []any
	fail   map[reflect.Type]error
}

// NewRecorder is an empty recorder.
func NewRecorder() *Recorder { return &Recorder{fail: map[reflect.Type]error{}} }

// Dispatch implements egypay.Dispatcher.
func (r *Recorder) Dispatch(_ context.Context, event any) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	if err, ok := r.fail[reflect.TypeOf(event)]; ok {
		return err
	}
	r.events = append(r.events, event)
	return nil
}

// FailOn makes events like sample fail with err (nil stops failing them).
func (r *Recorder) FailOn(sample any, err error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if err == nil {
		delete(r.fail, reflect.TypeOf(sample))
		return
	}
	r.fail[reflect.TypeOf(sample)] = err
}

// All are every recorded event, in order.
func (r *Recorder) All() []any {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]any(nil), r.events...)
}

// Reset forgets the recorded events.
func (r *Recorder) Reset() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.events = nil
}

// Of are the recorded events of type T.
func Of[T any](r *Recorder) []T {
	var out []T
	for _, e := range r.All() {
		if v, ok := e.(T); ok {
			out = append(out, v)
		}
	}
	return out
}

// Count is how many events of type T were recorded.
func Count[T any](r *Recorder) int { return len(Of[T](r)) }

// Harness is an egypay manager on a migrated database, with the fake driver as the default
// gateway, an event recorder and a test clock.
type Harness struct {
	T       testing.TB
	Engine  string
	DB      *db.DB
	Egypay  *egypay.Egypay
	Fake    *fake.Gateway
	Events  *Recorder
	Clock   *Clock
	Context context.Context
}

// Migrate runs egypay's migrations on conn.
func Migrate(ctx context.Context, conn *db.DB) error {
	_, err := db.Migrator{DB: conn, Migrations: migrations.All()}.Migrate(conn.Context(ctx))
	return err
}

// Env is the test environment: the application at https://shop.test, the fake driver as the
// default gateway with its test secret, the status route on and the return pages /paid,
// /failed and /pending.
func Env() map[string]string {
	return map[string]string{
		"APP_URL":                   "https://shop.test",
		"EGYPAY_DEFAULT":            "fake",
		"EGYPAY_FAKE_SECRET":        fake.TestSecret,
		"EGYPAY_STATUS_ROUTE":       "true",
		"EGYPAY_RETURN_SUCCESS_URL": "/paid",
		"EGYPAY_RETURN_FAILURE_URL": "/failed",
		"EGYPAY_RETURN_PENDING_URL": "/pending",
	}
}

// Config is the test configuration (Env) with extra variables on top.
func Config(extra ...map[string]string) *egypay.Config {
	vars := Env()
	for _, m := range extra {
		for k, v := range m {
			vars[k] = v
		}
	}
	return egypay.FromEnv(egypay.MapEnv(vars))
}

// ConfigWith is a config func for Engines with extra variables.
func ConfigWith(extra map[string]string) func() *egypay.Config {
	return func() *egypay.Config { return Config(extra) }
}

// Send sends request (its method, headers and body) to egypay's routes at path, with the
// harness's context, and returns the response.
func (h *Harness) Send(method, path string, request *gateway.IncomingRequest) *httptest.ResponseRecorder {
	var body io.Reader = http.NoBody
	if request != nil {
		body = bytes.NewReader(request.Body)
	}
	r := httptest.NewRequestWithContext(h.Context, method, path, body)
	if request != nil {
		for name, value := range request.Headers {
			r.Header.Set(name, value)
		}
	}
	w := httptest.NewRecorder()
	h.Egypay.Handler().ServeHTTP(w, r)
	return w
}

// Post posts a webhook to path.
func (h *Harness) Post(path string, request *gateway.IncomingRequest) *httptest.ResponseRecorder {
	return h.Send(http.MethodPost, path, request)
}

// Get requests path.
func (h *Harness) Get(path string) *httptest.ResponseRecorder {
	return h.Send(http.MethodGet, path, nil)
}

// New is a harness on conn (migrated here) with config (Config() when nil).
func New(t testing.TB, conn *db.DB, config *egypay.Config) *Harness {
	t.Helper()
	if config == nil {
		config = Config()
	}
	ctx := context.Background()
	if err := Migrate(ctx, conn); err != nil {
		t.Fatalf("migrate: %v", err)
	}
	clock := NewClock(time.Date(2026, 1, 15, 10, 0, 0, 0, time.UTC))
	events := NewRecorder()
	e := egypay.New(config).SetDatabase(conn).SetEvents(events).SetLogger(slog.New(slog.DiscardHandler))
	h := &Harness{T: t, DB: conn, Egypay: e, Events: events, Clock: clock, Context: clock.Context(ctx)}
	h.Fake = e.Fake("fake")
	return h
}

// Engines runs fn once per configured engine (sqlite always; mysql and postgres when
// EGYPAY_TEST_MYSQL_URL / EGYPAY_TEST_POSTGRES_URL are set) as subtests, each on a fresh
// migrated database.
func Engines(t *testing.T, config func() *egypay.Config, fn func(t *testing.T, h *Harness)) {
	t.Helper()
	for _, engine := range testdb.Engines {
		t.Run(engine, func(t *testing.T) {
			h := Fresh(t, engine, config)
			fn(t, h)
		})
	}
}

// Fresh is a harness on a fresh database of engine (the test is skipped when the engine is not
// configured).
func Fresh(t testing.TB, engine string, config func() *egypay.Config) *Harness {
	t.Helper()
	if _, ok := testdb.Server(engine); !ok {
		t.Skipf("%s is not configured", engine)
	}
	conn, _, cleanup, err := testdb.Fresh(context.Background(), engine, t.TempDir())
	if err != nil {
		t.Fatalf("open %s: %v", engine, err)
	}
	t.Cleanup(cleanup)
	var c *egypay.Config
	if config != nil {
		c = config()
	}
	h := New(t, conn, c)
	h.Engine = engine
	return h
}

// Payments is the payment service.
func (h *Harness) Payments() *egypay.Payments { return h.Egypay.Payments() }

// Checkout starts a payment of minor EGP piastres on the default gateway, failing the test on
// an error.
func (h *Harness) Checkout(minor int64) *egypay.StartedPayment {
	h.T.Helper()
	started, err := h.Payments().Checkout(h.Context, "", gateway.NewCheckoutRequest(gateway.EGPMoney(minor)))
	if err != nil {
		h.T.Fatalf("checkout: %v", err)
	}
	return started
}

// Result is a call's value and error, checked with In.
type Result[T any] struct {
	value T
	err   error
}

// Must wraps a call's results: egypaytest.Must(payments.Find(ctx, ref)).In(t).
func Must[T any](value T, err error) Result[T] { return Result[T]{value, err} }

// In is the value, failing t on an error.
func (r Result[T]) In(t testing.TB) T {
	t.Helper()
	if r.err != nil {
		t.Fatalf("unexpected error: %v", r.err)
	}
	return r.value
}

// Code is err's egypay error code ("" for nil or a foreign error).
func Code(err error) string {
	if ge := gateway.AsError(err); ge != nil {
		return string(ge.Code)
	}
	if err != nil {
		return fmt.Sprintf("foreign: %v", err)
	}
	return ""
}

// DBContext is the harness's context bound to its database.
func (h *Harness) DBContext() context.Context { return h.DB.Context(h.Context) }

// Count is how many rows table holds.
func (h *Harness) Count(table string) int {
	h.T.Helper()
	n, err := db.Table(table).Count(h.DBContext())
	if err != nil {
		h.T.Fatalf("count %s: %v", table, err)
	}
	return n
}

// Receipts are every stored webhook receipt, oldest first.
func (h *Harness) Receipts() []store.WebhookReceipt {
	h.T.Helper()
	rows, err := db.Table(store.Receipts).OrderBy("id").Get[store.WebhookReceipt](h.DBContext())
	if err != nil {
		h.T.Fatalf("receipts: %v", err)
	}
	return rows
}

// OutboxRows are every outbox row, oldest first.
func (h *Harness) OutboxRows() []store.OutboxEntry {
	h.T.Helper()
	rows, err := db.Table(store.Outbox).OrderBy("id").Get[store.OutboxEntry](h.DBContext())
	if err != nil {
		h.T.Fatalf("outbox: %v", err)
	}
	return rows
}
