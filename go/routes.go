package egypay

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"strings"

	"go.laravel.com/routing"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// The largest webhook or return body egypay reads.
const maxBody = 1 << 20

// Routes registers egypay's HTTP routes under /{prefix} on a Laravel router: webhooks, the
// shared callback, the return page and (when enabled) the status lookup. They are raw handlers:
// webhooks need the exact body the provider signed.
func (e *Egypay) Routes(router *routing.Router) {
	prefix := "/" + strings.Trim(e.config.Prefix, "/")
	handler := e.Handler()
	router.Handle(prefix+"/webhooks/{driver}/{tenant?}", handler)
	router.Handle(prefix+"/callback/{tenant?}", handler)
	router.Handle(prefix+"/return/{driver}/{tenant?}", handler)
	router.Handle("GET "+prefix+"/transactions/{reference}/{tenant?}", handler)
	if e.config.Routing.AdminRoutes {
		router.Handle("POST "+prefix+"/routing/simulate/{tenant?}", handler)
		router.Handle("POST "+prefix+"/routing/validate/{tenant?}", handler)
		router.Handle("GET "+prefix+"/routing/rules/{tenant?}", handler)
		router.Handle("PUT "+prefix+"/routing/rules/{id}/{tenant?}", handler)
	}
}

// Handler serves egypay's routes (paths under /{prefix}/) as a plain http.Handler.
func (e *Egypay) Handler() http.Handler { return http.HandlerFunc(e.serve) }

func respondJSON(w http.ResponseWriter, status int, body string) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_, _ = io.WriteString(w, body)
}

func jsonError(w http.ResponseWriter, status int, message string) {
	respondJSON(w, status, errorBody(message))
}

func (e *Egypay) serve(w http.ResponseWriter, r *http.Request) {
	prefix := "/" + strings.Trim(e.config.Prefix, "/") + "/"
	rest, ok := strings.CutPrefix(r.URL.Path, prefix)
	if !ok {
		jsonError(w, http.StatusNotFound, "not found")
		return
	}
	segments := strings.Split(strings.Trim(rest, "/"), "/")
	for i, s := range segments {
		if unescaped, err := url.PathUnescape(s); err == nil {
			segments[i] = unescaped
		}
	}
	kind, args := segments[0], segments[1:]
	if kind == "routing" {
		e.serveRoutingAdmin(w, r, args)
		return
	}
	need := 1
	if kind == "callback" {
		need = 0
	}
	if len(args) < need || len(args) > need+1 || (need == 1 && args[0] == "") {
		jsonError(w, http.StatusNotFound, "not found")
		return
	}
	tenant := ""
	if len(args) == need+1 {
		tenant = args[need]
	}
	ctx, payments, ok := e.enter(r.Context(), w, tenant)
	if !ok {
		return
	}
	switch kind {
	case "webhooks", "callback":
		request, err := incoming(r)
		if err != nil {
			jsonError(w, http.StatusBadRequest, "unreadable body")
			return
		}
		var response WebhookResponse
		if kind == "callback" {
			response = payments.HandleAnyWebhook(ctx, request)
		} else {
			response = payments.HandleWebhook(ctx, args[0], request)
		}
		w.Header().Set("Content-Type", response.ContentType)
		w.Header().Set("Cache-Control", "no-store")
		w.WriteHeader(response.Status)
		_, _ = io.WriteString(w, response.Body)
	case "return":
		if r.Method != http.MethodGet && r.Method != http.MethodPost {
			jsonError(w, http.StatusMethodNotAllowed, "method not allowed")
			return
		}
		request, err := incoming(r)
		if err != nil {
			jsonError(w, http.StatusBadRequest, "unreadable body")
			return
		}
		target, err := payments.ResolveReturn(ctx, args[0], request)
		if err != nil {
			jsonError(w, webhookStatus(err), "return could not be handled")
			return
		}
		w.Header().Set("Location", target)
		w.Header().Set("Cache-Control", "no-store")
		w.WriteHeader(http.StatusSeeOther)
	case "transactions":
		if r.Method != http.MethodGet && r.Method != http.MethodHead {
			jsonError(w, http.StatusMethodNotAllowed, "method not allowed")
			return
		}
		if !e.config.StatusRoute {
			jsonError(w, http.StatusNotFound, "not found")
			return
		}
		payment, err := payments.Find(ctx, args[0])
		if err != nil {
			e.log().ErrorContext(ctx, "egypay status lookup failed", "error", err)
			jsonError(w, http.StatusInternalServerError, "status lookup failed")
			return
		}
		if payment == nil {
			jsonError(w, http.StatusNotFound, "not found")
			return
		}
		body, _ := json.Marshal(payment.Frontend())
		respondJSON(w, http.StatusOK, string(body))
	default:
		jsonError(w, http.StatusNotFound, "not found")
	}
}

// enter resolves the URL's tenant segment: none is the central application; a tenant needs
// tenancy and a known tenant (404 otherwise).
func (e *Egypay) enter(ctx context.Context, w http.ResponseWriter, tenant string) (context.Context, *Payments, bool) {
	if tenant == "" {
		return WithTenant(ctx, ""), e.Payments().Scope(ScopeCentral), true
	}
	tenants := e.Tenancy()
	if tenants == nil {
		jsonError(w, http.StatusNotFound, "unknown tenant")
		return nil, nil, false
	}
	_, found, err := tenants.Tenant(ctx, tenant)
	if err != nil {
		e.log().ErrorContext(ctx, "egypay could not enter the tenant", "tenant", tenant, "error", err)
		jsonError(w, http.StatusInternalServerError, "tenant could not be entered")
		return nil, nil, false
	}
	if !found {
		jsonError(w, http.StatusNotFound, "unknown tenant")
		return nil, nil, false
	}
	return WithTenant(ctx, tenant), e.Payments().Scope(TenantScope(tenant)), true
}

// incoming is the provider-facing view of an HTTP request: method, lower-cased headers, the
// query in order and the raw body.
func incoming(r *http.Request) (*gateway.IncomingRequest, error) {
	var body []byte
	if r.Body != nil {
		var err error
		body, err = io.ReadAll(io.LimitReader(r.Body, maxBody))
		if err != nil {
			return nil, err
		}
	}
	headers := make(map[string]string, len(r.Header))
	for name, values := range r.Header {
		if len(values) > 0 {
			headers[strings.ToLower(name)] = values[0]
		}
	}
	return &gateway.IncomingRequest{
		Method:  r.Method,
		Headers: headers,
		Query:   gateway.ParseForm(r.URL.RawQuery),
		Body:    body,
	}, nil
}

// PageURL is a return page with the payment's reference (when known) and status.
func PageURL(base string, reference, status string) string {
	parts := []string{}
	if reference != "" {
		parts = append(parts, "reference="+url.QueryEscape(reference))
	}
	parts = append(parts, "status="+url.QueryEscape(status))
	separator := "?"
	if strings.Contains(base, "?") {
		separator = "&"
	}
	return base + separator + strings.Join(parts, "&")
}

// ResolveReturn handles a customer coming back from provider's page: it verifies the return,
// inquires the payment (the query is never trusted to settle it) and picks the success,
// failure or pending page.
func (p *Payments) ResolveReturn(ctx context.Context, provider string, request *gateway.IncomingRequest) (string, error) {
	owner := p.Owner(ctx)
	pages := p.e.config.Returns
	driver, err := p.DriverFor(ctx, owner, provider)
	if err != nil {
		return "", err
	}
	outcome, err := driver.VerifyReturn(ctx, request)
	if err != nil {
		p.e.log().WarnContext(ctx, "egypay return failed verification", "provider", provider, "error", err)
		return PageURL(pages.PendingURL, "", "unverified"), nil
	}
	payment, err := store.FindForProvider(p.in(ctx, owner), owner.Key(), provider, outcome.Reference, outcome.ProviderReference, nil)
	if err != nil {
		return "", err
	}
	if payment == nil {
		return PageURL(pages.PendingURL, "", "unknown"), nil
	}
	status := payment.Status
	if result, err := p.syncPayment(ctx, payment); err == nil {
		status = result.payment.Status
	} else {
		p.e.log().WarnContext(ctx, "egypay return inquiry failed", "provider", provider, "reference", payment.Reference, "error", err)
	}
	page := pages.PendingURL
	switch {
	case status.IsPaid() || status == gateway.StatusAuthorized:
		page = pages.SuccessURL
	case status.IsUnsuccessful():
		page = pages.FailureURL
	}
	return PageURL(page, payment.Reference, string(status)), nil
}
