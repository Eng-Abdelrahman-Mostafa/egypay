package gateway

import (
	"crypto/rand"
	"fmt"
	"strings"
)

// Language is the checkout page language.
type Language string

// The languages.
const (
	Arabic  Language = "ar"
	English Language = "en"
)

// Customer is who pays.
type Customer struct {
	ID        *string `json:"id"`
	FirstName string  `json:"first_name"`
	LastName  string  `json:"last_name"`
	Email     string  `json:"email"`
	Phone     string  `json:"phone"`
	City      *string `json:"city"`
	Street    *string `json:"street"`
	Country   *string `json:"country"`
}

// FullName is "first last", trimmed.
func (c Customer) FullName() string { return strings.TrimSpace(c.FirstName + " " + c.LastName) }

// FirstNameOrNA is the first name, or "NA" when blank.
func (c Customer) FirstNameOrNA() string { return orNA(c.FirstName) }

// LastNameOrNA is the last name, or "NA" when blank.
func (c Customer) LastNameOrNA() string { return orNA(c.LastName) }

func orNA(v string) string {
	if strings.TrimSpace(v) == "" {
		return "NA"
	}
	return v
}

// Item is one line of an order.
type Item struct {
	ID          string  `json:"id"`
	Name        string  `json:"name"`
	Description *string `json:"description"`
	UnitPrice   Money   `json:"unit_price"`
	Quantity    uint32  `json:"quantity"`
}

// TotalMinor is unit price × quantity.
func (i Item) TotalMinor() int64 { return i.UnitPrice.Minor * int64(i.Quantity) }

// CheckoutRequest is a payment to start.
type CheckoutRequest struct {
	Reference      string         `json:"reference"`
	Amount         Money          `json:"amount"`
	Description    *string        `json:"description"`
	Customer       Customer       `json:"customer"`
	Items          []Item         `json:"items"`
	Methods        []Method       `json:"methods"`
	ReturnURL      *string        `json:"return_url"`
	WebhookURL     *string        `json:"webhook_url"`
	Language       Language       `json:"language"`
	ExpiresIn      *uint64        `json:"expires_in"`
	Metadata       map[string]any `json:"metadata"`
	Options        map[string]any `json:"options"`
	IdempotencyKey *string        `json:"idempotency_key"`
	OnBehalfOf     *string        `json:"on_behalf_of"`
}

// NewCheckoutRequest is a request for amount with a fresh reference.
func NewCheckoutRequest(amount Money) *CheckoutRequest {
	return &CheckoutRequest{Reference: NewReference(), Amount: amount, Language: Arabic,
		Items: []Item{}, Methods: []Method{}, Metadata: map[string]any{}, Options: map[string]any{}}
}

// UnmarshalJSON fills defaults (language ar, empty collections).
func (r *CheckoutRequest) UnmarshalJSON(data []byte) error {
	type plain CheckoutRequest
	var p plain
	if err := UnmarshalJSON(data, &p); err != nil {
		return err
	}
	*r = CheckoutRequest(p)
	if r.Language == "" {
		r.Language = Arabic
	}
	if r.Language != Arabic && r.Language != English {
		return fmt.Errorf("unknown language %q", r.Language)
	}
	if r.Items == nil {
		r.Items = []Item{}
	}
	if r.Methods == nil {
		r.Methods = []Method{}
	}
	if r.Metadata == nil {
		r.Metadata = map[string]any{}
	}
	if r.Options == nil {
		r.Options = map[string]any{}
	}
	return nil
}

// OptionString is a non-blank string option.
func (r *CheckoutRequest) OptionString(key string) (string, bool) {
	v, ok := r.Options[key].(string)
	if !ok || strings.TrimSpace(v) == "" {
		return "", false
	}
	return v, true
}

// OptionBool reports a true boolean option.
func (r *CheckoutRequest) OptionBool(key string) bool {
	v, ok := r.Options[key].(bool)
	return ok && v
}

// PrimaryMethod is the first requested method.
func (r *CheckoutRequest) PrimaryMethod() (Method, bool) {
	if len(r.Methods) == 0 {
		return Method{}, false
	}
	return r.Methods[0], true
}

// DescriptionOr is the description or a fallback.
func (r *CheckoutRequest) DescriptionOr(fallback string) string {
	if r.Description != nil {
		return *r.Description
	}
	return fallback
}

// ItemsOrTotal is the items, or one line for the whole amount.
func (r *CheckoutRequest) ItemsOrTotal() []Item {
	if len(r.Items) > 0 {
		return r.Items
	}
	return []Item{{ID: r.Reference, Name: r.DescriptionOr("Payment " + r.Reference),
		UnitPrice: r.Amount, Quantity: 1}}
}

// Validate checks the amount, the reference and the items.
func (r *CheckoutRequest) Validate() error {
	if r.Amount.Minor <= 0 {
		return ErrInvalidRequest("the amount must be positive, got %s", r.Amount)
	}
	if strings.TrimSpace(r.Reference) == "" || len(r.Reference) > 64 {
		return ErrInvalidRequest("the reference must be 1 to 64 characters")
	}
	if len(r.Items) > 0 {
		var total int64
		for _, item := range r.Items {
			if item.UnitPrice.Currency != r.Amount.Currency {
				return ErrInvalidRequest("every item must be in the payment's currency")
			}
			total += item.TotalMinor()
		}
		if total != r.Amount.Minor {
			return ErrInvalidRequest("the items add up to %d minor units, the amount is %d", total, r.Amount.Minor)
		}
	}
	return nil
}

const referenceAlphabet = "abcdefghijklmnopqrstuvwxyz234567"

// RandomToken is n characters of the lower-case base32 alphabet.
func RandomToken(n int) string {
	buf := make([]byte, n)
	if _, err := rand.Read(buf); err != nil {
		panic(err)
	}
	for i, b := range buf {
		buf[i] = referenceAlphabet[int(b)%len(referenceAlphabet)]
	}
	return string(buf)
}

// NewReference is "pay_" and 24 random characters.
func NewReference() string { return "pay_" + RandomToken(24) }

// Action types.
const (
	ActionRedirect      = "redirect"
	ActionIframe        = "iframe"
	ActionHostedSession = "hosted_session"
	ActionLightbox      = "lightbox"
	ActionReferenceCode = "reference_code"
	ActionAwaitApproval = "await_approval"
)

// Action is what the frontend does to continue a checkout: exactly one of the types above,
// with its fields.
type Action struct {
	Type string
	// URL (redirect, iframe, hosted_session).
	URL string
	// SessionID, ScriptURL and PublicKey (hosted_session; ScriptURL also lightbox).
	SessionID string
	ScriptURL *string
	PublicKey *string
	// Params (lightbox).
	Params map[string]any
	// Code, Network, ExpiresAt and QRCode (reference_code; QRCode also await_approval).
	Code      string
	Network   string
	ExpiresAt *string
	QRCode    *string
	// Channel (await_approval).
	Channel string
}

// Redirect sends the payer to url.
func Redirect(url string) Action { return Action{Type: ActionRedirect, URL: url} }

// Iframe embeds url.
func Iframe(url string) Action { return Action{Type: ActionIframe, URL: url} }

// HostedSession opens a provider session.
func HostedSession(sessionID, url string, scriptURL, publicKey *string) Action {
	return Action{Type: ActionHostedSession, SessionID: sessionID, URL: url, ScriptURL: scriptURL, PublicKey: publicKey}
}

// Lightbox opens a provider lightbox script with params.
func Lightbox(scriptURL string, params map[string]any) Action {
	return Action{Type: ActionLightbox, ScriptURL: &scriptURL, Params: params}
}

// ReferenceCode shows a code to pay at a network.
func ReferenceCode(code, network string, expiresAt, qrCode *string) Action {
	return Action{Type: ActionReferenceCode, Code: code, Network: network, ExpiresAt: expiresAt, QRCode: qrCode}
}

// AwaitApproval waits for the payer to approve on a channel.
func AwaitApproval(channel string, qrCode *string) Action {
	return Action{Type: ActionAwaitApproval, Channel: channel, QRCode: qrCode}
}

// Link is the URL the payer opens, when the action has one.
func (a Action) Link() (string, bool) {
	switch a.Type {
	case ActionRedirect, ActionIframe, ActionHostedSession:
		return a.URL, true
	}
	return "", false
}

// MarshalJSON writes the tagged form with exactly the type's fields.
func (a Action) MarshalJSON() ([]byte, error) {
	out := map[string]any{"type": a.Type}
	switch a.Type {
	case ActionRedirect, ActionIframe:
		out["url"] = a.URL
	case ActionHostedSession:
		out["session_id"], out["url"], out["script_url"], out["public_key"] = a.SessionID, a.URL, a.ScriptURL, a.PublicKey
	case ActionLightbox:
		script := ""
		if a.ScriptURL != nil {
			script = *a.ScriptURL
		}
		params := a.Params
		if params == nil {
			params = map[string]any{}
		}
		out["script_url"], out["params"] = script, params
	case ActionReferenceCode:
		out["code"], out["network"], out["expires_at"], out["qr_code"] = a.Code, a.Network, a.ExpiresAt, a.QRCode
	case ActionAwaitApproval:
		out["channel"], out["qr_code"] = a.Channel, a.QRCode
	}
	var buf strings.Builder
	buf.Write(MustJSON(out))
	return []byte(buf.String()), nil
}

// UnmarshalJSON reads the tagged form.
func (a *Action) UnmarshalJSON(data []byte) error {
	var raw struct {
		Type      string         `json:"type"`
		URL       string         `json:"url"`
		SessionID string         `json:"session_id"`
		ScriptURL *string        `json:"script_url"`
		PublicKey *string        `json:"public_key"`
		Params    map[string]any `json:"params"`
		Code      string         `json:"code"`
		Network   string         `json:"network"`
		ExpiresAt *string        `json:"expires_at"`
		QRCode    *string        `json:"qr_code"`
		Channel   string         `json:"channel"`
	}
	if err := UnmarshalJSON(data, &raw); err != nil {
		return err
	}
	*a = Action(raw)
	switch a.Type {
	case ActionRedirect, ActionIframe, ActionHostedSession, ActionLightbox, ActionReferenceCode, ActionAwaitApproval:
		return nil
	}
	return fmt.Errorf("unknown checkout action %q", a.Type)
}

// Checkout is a started payment.
type Checkout struct {
	Provider          string  `json:"provider"`
	Reference         string  `json:"reference"`
	ProviderReference *string `json:"provider_reference"`
	Status            Status  `json:"status"`
	Action            Action  `json:"action"`
	Amount            Money   `json:"amount"`
	RawRequest        any     `json:"raw_request"`
	RawResponse       any     `json:"raw_response"`
}

// Link is the action's URL.
func (c *Checkout) Link() (string, bool) { return c.Action.Link() }

// Frontend is what a frontend needs: reference, provider, status, the amount, the link and the
// action.
func (c *Checkout) Frontend() map[string]any {
	var link any
	if l, ok := c.Link(); ok {
		link = l
	}
	return map[string]any{
		"reference": c.Reference, "provider": c.Provider, "status": c.Status,
		"amount": c.Amount.Decimal(), "amount_minor": c.Amount.Minor,
		"currency": c.Amount.Currency, "link": link, "redirect_url": link, "payment_link": link,
		"action": c.Action,
	}
}
