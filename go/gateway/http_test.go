package gateway_test

import (
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	laravel "go.laravel.com"
	"go.laravel.com/httpclienttest"
	"go.laravel.com/laraveltest"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

func config() *gateway.DriverConfig {
	return gateway.NewDriverConfig("paymob").Credential("secret_key", "sk_test_secret_value")
}

// Without an application in ctx, requests go through a standalone client.
func TestStandaloneTransportSendsTheRequest(t *testing.T) {
	var got *http.Request
	var body []byte
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got = r
		body, _ = io.ReadAll(r.Body)
		w.WriteHeader(201)
		_, _ = w.Write([]byte(`{"id": 7}`))
	}))
	defer server.Close()
	res, err := gateway.NewHTTP(config()).PostJSON(context.Background(), server.URL+"/v1/x",
		[]gateway.Header{{Name: "Authorization", Value: "Token abc"}}, map[string]any{"a": 1})
	if err != nil {
		t.Fatal(err)
	}
	if res.Status != 201 || gateway.ValueText(res.Body.(map[string]any)["id"]) != "7" {
		t.Fatalf("unexpected response %+v", res)
	}
	if got.Header.Get("Accept") != "application/json" || got.Header.Get("Content-Type") != "application/json" ||
		got.Header.Get("Authorization") != "Token abc" || string(body) != `{"a":1}` {
		t.Fatalf("unexpected request %v %s", got.Header, body)
	}
}

// A refused connection never reached the provider: failover is allowed.
func TestRefusedConnectionIsNeverConnected(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	address := listener.Addr().String()
	listener.Close()
	_, err = gateway.NewHTTP(config()).PostJSON(context.Background(), "http://"+address+"/x", nil, map[string]any{})
	e := gateway.AsError(err)
	if e.Code != gateway.CodeHTTP || e.Connected || e.Timeout || !e.AllowsFailover() {
		t.Fatalf("a refused connection must be a never-connected HTTP error: %#v", e)
	}
}

// A timeout after connecting is ambiguous: the provider may have acted.
func TestTimeoutIsAmbiguous(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		time.Sleep(300 * time.Millisecond)
	}))
	defer server.Close()
	ctx := gateway.WithHTTPTimeout(context.Background(), 50*time.Millisecond)
	_, err := gateway.NewHTTP(config()).PostJSON(ctx, server.URL, nil, map[string]any{})
	e := gateway.AsError(err)
	if e.Code != gateway.CodeHTTP || !e.Timeout || e.AllowsFailover() {
		t.Fatalf("a timeout must be ambiguous: %#v", e)
	}
}

// Inside an application, requests go through the application's client, so its fakes apply.
func TestApplicationTransportUsesTheApplicationsClient(t *testing.T) {
	client := laraveltest.New(t, laravel.Options{})
	httpclienttest.New(client).
		Respond("accept.paymob.com/ok", httpclienttest.JSON(map[string]any{"token": "t"})).
		Respond("accept.paymob.com/down", httpclienttest.FailedConnection())
	res, err := gateway.NewHTTP(config()).PostJSON(client.Context(), "https://accept.paymob.com/ok", nil, map[string]any{})
	if err != nil || res.Status != 200 {
		t.Fatalf("faked response expected: %v %+v", err, res)
	}
	_, err = gateway.NewHTTP(config()).PostJSON(client.Context(), "https://accept.paymob.com/down", nil, map[string]any{})
	var e *gateway.Error
	if !errors.As(err, &e) || e.Connected {
		t.Fatalf("a faked failed connection is never connected: %#v", err)
	}
}

// Provider error messages never carry the configured secrets.
func TestErrorMessagesAreRedacted(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(401)
		_, _ = w.Write([]byte(`{"detail": "bad key sk_test_secret_value"}`))
	}))
	defer server.Close()
	http := gateway.NewHTTP(config())
	res, err := http.PostJSON(context.Background(), server.URL, nil, map[string]any{})
	if err != nil {
		t.Fatal(err)
	}
	_, err = http.Ensure(res, func(body any) (string, string) {
		m, _ := gateway.Text(body, "/detail")
		return "", m
	})
	if e := gateway.AsError(err); e.Status != 401 || e.Message != "bad key [redacted]" {
		t.Fatalf("unexpected %#v", e)
	}
}
