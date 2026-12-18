package routing

import (
	"encoding/json"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// What rules are evaluated against: the RoutingContext an application builds for a checkout, and
// the customer's country resolved from CountrySignals.
//
// egypay never reads request headers on its own: the application passes what it knows. An IP
// country header is only worth something behind the edge that sets it, and only when the origin
// accepts traffic from that edge alone (CountrySignalsFromHeaders).

// CountrySignals are the signals a customer's country is resolved from.
type CountrySignals struct {
	// Explicit is what the application knows (a profile setting, verified KYC).
	Explicit *string `json:"explicit,omitempty"`
	// Billing is the billing address's country.
	Billing *string `json:"billing,omitempty"`
	// IP is a trusted edge's IP country header (XX = unknown and T1 = Tor count as absent).
	IP *string `json:"ip,omitempty"`
	// Phone is an E.164 phone number (+20… → EG) or a country code.
	Phone *string `json:"phone,omitempty"`
}

// TrustedEdge is an edge (CDN) that sets a country header.
type TrustedEdge int

// The trusted edges.
const (
	// EdgeCloudflare sets CF-IPCountry.
	EdgeCloudflare TrustedEdge = iota
	// EdgeVercel sets X-Vercel-IP-Country.
	EdgeVercel
	// EdgeCloudFront sets CloudFront-Viewer-Country.
	EdgeCloudFront
)

// Header is the header the edge sets (lower case).
func (e TrustedEdge) Header() string {
	switch e {
	case EdgeVercel:
		return "x-vercel-ip-country"
	case EdgeCloudFront:
		return "cloudfront-viewer-country"
	}
	return "cf-ipcountry"
}

// CountrySignalsFromHeaders reads the IP country from the one header edge sets. Call it only when
// the application runs behind that edge and its origin accepts traffic from the edge alone:
// anyone reaching the origin directly can send the header. headers are (name, value) pairs.
func CountrySignalsFromHeaders(headers [][2]string, edge TrustedEdge) CountrySignals {
	wanted := edge.Header()
	for _, h := range headers {
		if asciiEqualFold(h[0], wanted) {
			value := h[1]
			return CountrySignals{IP: &value}
		}
	}
	return CountrySignals{}
}

// CountrySource is which signal decided customer.country.
type CountrySource string

// The country sources.
const (
	SourceExplicit CountrySource = "explicit"
	SourceBilling  CountrySource = "billing"
	SourcePhone    CountrySource = "phone"
	SourceIP       CountrySource = "ip"
)

// ParseCountrySource parses a wire name.
func ParseCountrySource(text string) (CountrySource, bool) {
	switch s := CountrySource(text); s {
	case SourceExplicit, SourceBilling, SourcePhone, SourceIP:
		return s, true
	}
	return "", false
}

// DefaultPrecedence is the default precedence: explicit, billing, phone, IP.
var DefaultPrecedence = []CountrySource{SourceExplicit, SourceBilling, SourcePhone, SourceIP}

// CountryResolution is the resolved country and where it came from; signals are kept as country
// codes only.
type CountryResolution struct {
	// Value is customer.country, when any signal was well-formed.
	Value *string `json:"value"`
	// Source is the signal it came from.
	Source *CountrySource `json:"source"`
	// Signals are each signal, normalised (nil when missing or malformed).
	Signals map[string]*string `json:"signals"`
	// IPAnonymous: the IP signal was T1 (Tor).
	IPAnonymous bool `json:"ip_anonymous"`
}

// NormalizeCountry is an ISO 3166-1 alpha-2 code, upper-cased, or false when malformed or XX.
func NormalizeCountry(text string) (string, bool) {
	code := asciiUpper(strings.TrimSpace(text))
	if len(code) != 2 || code == "XX" {
		return "", false
	}
	for i := 0; i < 2; i++ {
		if code[i] < 'A' || code[i] > 'Z' {
			return "", false
		}
	}
	return code, true
}

// PhoneCountry is the country of an E.164 number for calling codes that name one country (+1 is
// shared, so it is never derived). A two-letter code is taken as it is.
func PhoneCountry(phone string) (string, bool) {
	trimmed := strings.TrimSpace(phone)
	if len(trimmed) == 2 {
		return NormalizeCountry(trimmed)
	}
	rest, ok := strings.CutPrefix(trimmed, "+")
	if !ok {
		if rest, ok = strings.CutPrefix(trimmed, "00"); !ok {
			return "", false
		}
	}
	var digits strings.Builder
	for i := 0; i < len(rest); i++ {
		if rest[i] >= '0' && rest[i] <= '9' {
			digits.WriteByte(rest[i])
		}
	}
	d := digits.String()
	if len(d) < 7 {
		return "", false
	}
	// Longest prefix first: three-digit codes, then two, then one.
	for _, length := range []int{3, 2, 1} {
		prefix := d[:length]
		for _, cc := range callingCodes {
			if cc[0] == prefix {
				return cc[1], true
			}
		}
	}
	return "", false
}

// callingCodes are calling codes that belong to one country (ITU-T E.164 assignments).
var callingCodes = [][2]string{
	{"20", "EG"}, {"212", "MA"}, {"213", "DZ"}, {"216", "TN"}, {"218", "LY"}, {"249", "SD"},
	{"27", "ZA"}, {"30", "GR"}, {"31", "NL"}, {"32", "BE"}, {"33", "FR"}, {"34", "ES"},
	{"36", "HU"}, {"39", "IT"}, {"40", "RO"}, {"41", "CH"}, {"43", "AT"}, {"44", "GB"},
	{"45", "DK"}, {"46", "SE"}, {"47", "NO"}, {"48", "PL"}, {"49", "DE"}, {"52", "MX"},
	{"55", "BR"}, {"60", "MY"}, {"61", "AU"}, {"62", "ID"}, {"63", "PH"}, {"64", "NZ"},
	{"65", "SG"}, {"66", "TH"}, {"81", "JP"}, {"82", "KR"}, {"84", "VN"}, {"86", "CN"},
	{"90", "TR"}, {"91", "IN"}, {"92", "PK"}, {"234", "NG"}, {"254", "KE"}, {"351", "PT"},
	{"353", "IE"}, {"358", "FI"}, {"961", "LB"}, {"962", "JO"}, {"963", "SY"}, {"964", "IQ"},
	{"965", "KW"}, {"966", "SA"}, {"967", "YE"}, {"968", "OM"}, {"970", "PS"}, {"971", "AE"},
	{"973", "BH"}, {"974", "QA"},
}

// ResolveCountry resolves customer.country: the first well-formed signal in precedence wins.
func ResolveCountry(signals CountrySignals, precedence []CountrySource) CountryResolution {
	var ipRaw *string
	if signals.IP != nil {
		raw := asciiUpper(strings.TrimSpace(*signals.IP))
		ipRaw = &raw
	}
	resolution := CountryResolution{IPAnonymous: ipRaw != nil && *ipRaw == "T1", Signals: map[string]*string{}}
	opt := func(code string, ok bool) *string {
		if !ok {
			return nil
		}
		return &code
	}
	values := map[CountrySource]*string{}
	if ipRaw != nil && *ipRaw != "T1" {
		values[SourceIP] = opt(NormalizeCountry(*ipRaw))
	}
	if signals.Explicit != nil {
		values[SourceExplicit] = opt(NormalizeCountry(*signals.Explicit))
	}
	if signals.Billing != nil {
		values[SourceBilling] = opt(NormalizeCountry(*signals.Billing))
	}
	if signals.Phone != nil {
		values[SourcePhone] = opt(PhoneCountry(*signals.Phone))
	}
	for _, source := range DefaultPrecedence {
		resolution.Signals[string(source)] = values[source]
	}
	for _, source := range precedence {
		if v := values[source]; v != nil {
			value, src := *v, source
			resolution.Value, resolution.Source = &value, &src
			break
		}
	}
	return resolution
}

// RoutingContext is everything a rule can test about a checkout.
type RoutingContext struct {
	// Amount is the base amount (the intent's).
	Amount gateway.Money `json:"amount"`
	// Methods are the requested method kinds (empty: any).
	Methods []string `json:"methods"`
	// CountrySignals are the country signals.
	CountrySignals CountrySignals `json:"country_signals"`
	// CountryPrecedence is the signal precedence (nil: explicit, billing, phone, IP).
	CountryPrecedence []CountrySource `json:"country_precedence,omitzero"`
	// CustomerID is customer.id.
	CustomerID *string `json:"customer_id,omitempty"`
	// Groups is customer.groups (a set: sorted, unique).
	Groups []string `json:"groups"`
	// Returning is customer.returning.
	Returning *bool `json:"returning,omitempty"`
	// Scope is the owner key ("" = central); filled by egypay.
	Scope *string `json:"scope,omitempty"`
	// Tenant holds tenant.id, tenant.plan, tenant.type.
	Tenant map[string]string `json:"tenant"`
	// Channel is web, mobile, pos, api, admin, ….
	Channel *string `json:"channel,omitempty"`
	// Purpose is course, subscription, top_up, ….
	Purpose *string `json:"purpose,omitempty"`
	// OnBehalfOf is on_behalf_of.
	OnBehalfOf *bool `json:"on_behalf_of,omitempty"`
	// Metadata is metadata.<key> (string values only).
	Metadata map[string]string `json:"metadata"`
}

// NewContext is a context for a base amount.
func NewContext(amount gateway.Money) *RoutingContext {
	return &RoutingContext{Amount: amount, Methods: []string{}, Groups: []string{},
		Tenant: map[string]string{}, Metadata: map[string]string{}}
}

// ContextFromRequest is the context a checkout request implies: its amount, methods, customer id
// and country (as the explicit signal), on-behalf-of and string metadata.
func ContextFromRequest(request *gateway.CheckoutRequest) *RoutingContext {
	c := NewContext(request.Amount)
	for _, method := range request.Methods {
		c.Methods = append(c.Methods, method.Kind())
	}
	customer := request.Customer
	if customer.ID != nil && *customer.ID != "" {
		id := *customer.ID
		c.CustomerID = &id
	}
	if customer.Country != nil && *customer.Country != "" {
		country := *customer.Country
		c.CountrySignals.Explicit = &country
	}
	if request.OnBehalfOf != nil {
		v := *request.OnBehalfOf != ""
		c.OnBehalfOf = &v
	}
	c.Metadata = StringMetadata(request.Metadata)
	return c
}

// StringMetadata is the string values of request metadata (others are absent to rules).
func StringMetadata(metadata map[string]any) map[string]string {
	out := map[string]string{}
	for k, v := range metadata {
		if s, ok := v.(string); ok {
			out[k] = s
		}
	}
	return out
}

// ContextFromSpec parses the language-neutral context document
// (spec/schemas/routing-context.schema.json: amounts as {"minor": "100000", "currency": "EGP"},
// customer, tenant, metadata); invalid_request when it doesn't match the schema.
func ContextFromSpec(value any) (*RoutingContext, error) {
	invalid := func(what string) error { return gateway.ErrInvalidRequest("routing context: %s", what) }
	object, ok := value.(map[string]any)
	if !ok {
		return nil, invalid("not an object")
	}
	amount, ok := object["amount"]
	if !ok {
		return nil, invalid("`amount` is required")
	}
	amountObject, _ := amount.(map[string]any)
	var minor int64
	switch v := amountObject["minor"].(type) {
	case string:
		n, err := strconv.ParseInt(v, 10, 64)
		if err != nil {
			return nil, invalid("bad `amount.minor`")
		}
		minor = n
	case json.Number:
		n, err := strconv.ParseInt(v.String(), 10, 64)
		if err != nil {
			return nil, invalid("bad `amount.minor`")
		}
		minor = n
	default:
		return nil, invalid("`amount.minor` is required")
	}
	code, ok := amountObject["currency"].(string)
	if !ok {
		return nil, invalid("`amount.currency` is required")
	}
	currency, err := gateway.ParseCurrency(code)
	if err != nil {
		return nil, err
	}
	c := NewContext(gateway.NewMoney(minor, currency))
	strs := func(v any) []string {
		items, _ := v.([]any)
		out := []string{}
		for _, item := range items {
			if s, ok := item.(string); ok {
				out = append(out, s)
			}
		}
		return out
	}
	text := func(v any) *string {
		if s, ok := v.(string); ok {
			return &s
		}
		return nil
	}
	boolean := func(v any) *bool {
		if b, ok := v.(bool); ok {
			return &b
		}
		return nil
	}
	field := func(m any, key string) any {
		if o, ok := m.(map[string]any); ok {
			return o[key]
		}
		return nil
	}
	c.Methods = strs(object["methods"])
	if signals, ok := object["country_signals"]; ok {
		c.CountrySignals = CountrySignals{
			Explicit: text(field(signals, "explicit")),
			Billing:  text(field(signals, "billing")),
			IP:       text(field(signals, "ip")),
			Phone:    text(field(signals, "phone")),
		}
	}
	if precedence, ok := object["country_precedence"]; ok {
		list := []CountrySource{}
		for _, name := range strs(precedence) {
			source, ok := ParseCountrySource(name)
			if !ok {
				return nil, invalid("unknown country signal `" + name + "`")
			}
			list = append(list, source)
		}
		c.CountryPrecedence = list
	}
	if customer, ok := object["customer"]; ok {
		c.CustomerID = text(field(customer, "id"))
		c.Groups = sortedSet(strs(field(customer, "groups")))
		c.Returning = boolean(field(customer, "returning"))
	}
	c.Scope = text(object["scope"])
	if tenant, ok := object["tenant"].(map[string]any); ok {
		c.Tenant = StringMetadata(tenant)
	}
	c.Channel = text(object["channel"])
	c.Purpose = text(object["purpose"])
	c.OnBehalfOf = boolean(object["on_behalf_of"])
	if metadata, ok := object["metadata"].(map[string]any); ok {
		c.Metadata = StringMetadata(metadata)
	}
	return c, nil
}

// WithCountrySignals sets the country signals.
func (c *RoutingContext) WithCountrySignals(signals CountrySignals) *RoutingContext {
	c.CountrySignals = signals
	return c
}

// WithCountry sets the explicit country.
func (c *RoutingContext) WithCountry(country string) *RoutingContext {
	c.CountrySignals.Explicit = &country
	return c
}

// WithCountryPrecedence sets the signal precedence.
func (c *RoutingContext) WithCountryPrecedence(precedence ...CountrySource) *RoutingContext {
	c.CountryPrecedence = append([]CountrySource{}, precedence...)
	return c
}

// WithGroup adds a customer group.
func (c *RoutingContext) WithGroup(group string) *RoutingContext {
	c.Groups = sortedSet(append(c.Groups, group))
	return c
}

// WithReturning sets customer.returning.
func (c *RoutingContext) WithReturning(returning bool) *RoutingContext {
	c.Returning = &returning
	return c
}

// WithChannel sets channel.
func (c *RoutingContext) WithChannel(channel string) *RoutingContext {
	c.Channel = &channel
	return c
}

// WithPurpose sets purpose.
func (c *RoutingContext) WithPurpose(purpose string) *RoutingContext {
	c.Purpose = &purpose
	return c
}

// WithMethods sets the requested method kinds.
func (c *RoutingContext) WithMethods(methods ...string) *RoutingContext {
	c.Methods = append([]string{}, methods...)
	return c
}

// WithAttribute sets a free attribute: tenant.plan, tenant.type, tenant.id, customer.id, channel,
// purpose or metadata.<key>.
func (c *RoutingContext) WithAttribute(name, value string) *RoutingContext {
	if key, ok := strings.CutPrefix(name, "tenant."); ok {
		if c.Tenant == nil {
			c.Tenant = map[string]string{}
		}
		c.Tenant[key] = value
	} else if key, ok := strings.CutPrefix(name, "metadata."); ok {
		if c.Metadata == nil {
			c.Metadata = map[string]string{}
		}
		c.Metadata[key] = value
	} else {
		switch name {
		case "customer.id":
			c.CustomerID = &value
		case "channel":
			c.Channel = &value
		case "purpose":
			c.Purpose = &value
		}
	}
	return c
}

// ResolveCountry is the resolved country.
func (c *RoutingContext) ResolveCountry() CountryResolution {
	precedence := c.CountryPrecedence
	if precedence == nil {
		precedence = DefaultPrecedence
	}
	return ResolveCountry(c.CountrySignals, precedence)
}

type attrKind int

const (
	attrText attrKind = iota
	attrBool
	attrSet
	attrMoney
)

// attrValue is a normalised attribute value.
type attrValue struct {
	kind  attrKind
	text  string
	flag  bool
	set   []string // sorted, unique
	money gateway.Money
}

func textValue(s *string) *attrValue {
	if s == nil {
		return nil
	}
	return &attrValue{kind: attrText, text: *s}
}

func boolValue(b *bool) *attrValue {
	if b == nil {
		return nil
	}
	return &attrValue{kind: attrBool, flag: *b}
}

// value is the attribute's value, normalised for comparison (country and currency codes
// upper-cased; methods, channel and purpose lower-cased; everything else exact). nil = missing.
func (c *RoutingContext) value(attribute string, country CountryResolution) *attrValue {
	lower := func(s *string) *attrValue {
		if s == nil || *s == "" {
			return nil
		}
		return &attrValue{kind: attrText, text: asciiLower(strings.TrimSpace(*s))}
	}
	signal := func(name string) *attrValue { return textValue(country.Signals[name]) }
	switch attribute {
	case "customer.country":
		return textValue(country.Value)
	case "billing.country":
		return signal("billing")
	case "ip.country":
		return signal("ip")
	case "phone.country":
		return signal("phone")
	case "ip.anonymous":
		return &attrValue{kind: attrBool, flag: country.IPAnonymous}
	case "customer.id":
		return textValue(c.CustomerID)
	case "customer.groups":
		if len(c.Groups) == 0 {
			return nil
		}
		return &attrValue{kind: attrSet, set: sortedSet(c.Groups)}
	case "customer.returning":
		return boolValue(c.Returning)
	case "currency":
		return &attrValue{kind: attrText, text: c.Amount.Currency.Code()}
	case "amount":
		return &attrValue{kind: attrMoney, money: c.Amount}
	case "methods":
		var set []string
		for _, m := range c.Methods {
			if m = asciiLower(strings.TrimSpace(m)); m != "" {
				set = append(set, m)
			}
		}
		if len(set) == 0 {
			return nil
		}
		return &attrValue{kind: attrSet, set: sortedSet(set)}
	case "scope":
		return textValue(c.Scope)
	case "tenant.id", "tenant.plan", "tenant.type":
		if v, ok := c.Tenant[strings.TrimPrefix(attribute, "tenant.")]; ok {
			return &attrValue{kind: attrText, text: v}
		}
		return nil
	case "channel":
		return lower(c.Channel)
	case "purpose":
		return lower(c.Purpose)
	case "on_behalf_of":
		return boolValue(c.OnBehalfOf)
	}
	if key, ok := strings.CutPrefix(attribute, "metadata."); ok {
		if v, ok := c.Metadata[key]; ok {
			return &attrValue{kind: attrText, text: v}
		}
	}
	return nil
}

// Redacted is the context as stored on an intent: the customer id, metadata and raw signals are
// dropped (the trace keeps only the attribute names conditions referenced and country codes).
func (c *RoutingContext) Redacted() map[string]any {
	country := c.ResolveCountry()
	out := map[string]any{
		"amount":   gateway.ToValue(c.Amount),
		"currency": c.Amount.Currency.Code(),
	}
	if country.Value != nil {
		out["customer.country"] = *country.Value
	}
	if len(c.Methods) > 0 {
		out["methods"] = strList(c.Methods)
	}
	if len(c.Groups) > 0 {
		out["customer.groups"] = strList(sortedSet(c.Groups))
	}
	if c.Channel != nil {
		out["channel"] = *c.Channel
	}
	if c.Purpose != nil {
		out["purpose"] = *c.Purpose
	}
	for k, v := range c.Tenant {
		out["tenant."+k] = v
	}
	return out
}

// sortedSet is items sorted and de-duplicated (a new slice, never nil).
func sortedSet(items []string) []string {
	out := append([]string{}, items...)
	sortStrings(out)
	j := 0
	for i, item := range out {
		if i == 0 || item != out[j-1] {
			out[j] = item
			j++
		}
	}
	return out[:j]
}

// Attributes are the attributes a rule may name (metadata.<key> aside).
var Attributes = []string{
	"customer.country", "customer.id", "customer.groups", "customer.returning",
	"billing.country", "ip.country", "ip.anonymous", "phone.country", "currency", "amount",
	"methods", "scope", "tenant.id", "tenant.plan", "tenant.type", "channel", "purpose",
	"on_behalf_of", "now",
}

// PostHocAttributes are attributes known only after the provider reports them: never routing
// inputs.
var PostHocAttributes = []string{"card.bin_country", "payer.country"}

func contains(list []string, item string) bool {
	for _, v := range list {
		if v == item {
			return true
		}
	}
	return false
}

// IsAttribute reports whether attribute is in the vocabulary.
func IsAttribute(attribute string) bool {
	if contains(Attributes, attribute) {
		return true
	}
	key, ok := strings.CutPrefix(attribute, "metadata.")
	if !ok || key == "" || len(key) > 64 {
		return false
	}
	for i := 0; i < len(key); i++ {
		b := key[i]
		if !(b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || b >= '0' && b <= '9' || b == '_' || b == '.' || b == '-') {
			return false
		}
	}
	return true
}

// isCountryAttribute: country attributes' operands are upper-cased country codes.
func isCountryAttribute(attribute string) bool {
	switch attribute {
	case "customer.country", "billing.country", "ip.country", "phone.country":
		return true
	}
	return false
}

// isLowercaseAttribute: attributes compared lower-cased.
func isLowercaseAttribute(attribute string) bool {
	switch attribute {
	case "methods", "channel", "purpose":
		return true
	}
	return false
}

// isRedactedAttribute: attributes whose actual value the trace never records.
func isRedactedAttribute(attribute string) bool {
	return attribute == "customer.id" || strings.HasPrefix(attribute, "metadata.")
}
