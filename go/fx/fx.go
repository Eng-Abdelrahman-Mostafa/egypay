// Package fx converts amounts between currencies: exact rates, one rounding, locked quotes and
// refund shares.
//
// A payment is priced in its base currency (the intent's amount) and may be charged in another
// presentment currency (the attempt's amount). The conversion is exact rational arithmetic with a
// single rounding at the end:
//
//	exact  = base_minor × (rate / per) × 10^(exponent(to) − exponent(from)) × (10000 + markup_bps) / 10000
//	result = round(exact / step, rounding) × step
//
// rate / per is the number of `to` units per `from` unit, kept as two decimal strings so a rate
// like 1 USD = 48.25 EGP (EGP → USD: rate "1", per "48.25") stays exact. step is the gateway's
// granularity for that currency (1 unless the gateway documents otherwise). The result must be at
// least one minor unit: a positive amount that converts to nothing is an error
// (amount_too_small), never a free payment.
package fx

import (
	"context"
	"encoding/json"
	"math/big"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Rounding is how the one rounding of a conversion rounds.
type Rounding string

// The rounding modes.
const (
	// HalfUp rounds to the nearest; ties away from zero (the default; PHP's round()).
	HalfUp Rounding = "half_up"
	// HalfDown rounds to the nearest; ties toward zero.
	HalfDown Rounding = "half_down"
	// HalfEven rounds to the nearest; ties to the even neighbour (banker's rounding).
	HalfEven Rounding = "half_even"
	// Up rounds away from zero.
	Up Rounding = "up"
	// Down rounds toward zero.
	Down Rounding = "down"
	// Ceiling rounds toward positive infinity.
	Ceiling Rounding = "ceiling"
	// Floor rounds toward negative infinity.
	Floor Rounding = "floor"
	// Unnecessary allows no rounding: an inexact result is an error (rounding_necessary).
	Unnecessary Rounding = "unnecessary"
)

func (r Rounding) valid() bool {
	switch r {
	case HalfUp, HalfDown, HalfEven, Up, Down, Ceiling, Floor, Unnecessary:
		return true
	}
	return false
}

// String is the wire name (half_up, …).
func (r Rounding) String() string { return string(r) }

// ParseRounding parses a wire name (surrounding whitespace ignored); an unknown name is a config
// error.
func ParseRounding(text string) (Rounding, error) {
	r := Rounding(strings.TrimSpace(text))
	if !r.valid() {
		return "", gateway.ErrConfig("unknown rounding mode `%s`", strings.TrimSpace(text))
	}
	return r, nil
}

// UnmarshalJSON accepts the exact wire names.
func (r *Rounding) UnmarshalJSON(data []byte) error {
	var text string
	if err := json.Unmarshal(data, &text); err != nil {
		return err
	}
	if !Rounding(text).valid() {
		return gateway.ErrConfig("unknown rounding mode `%s`", text)
	}
	*r = Rounding(text)
	return nil
}

// Error is why a conversion or a refund share could not be computed. The codes are shared with
// the other ports and the conformance vectors.
type Error string

// The FX errors.
const (
	// ErrAmountTooSmall: a positive amount converted to less than one minor unit.
	ErrAmountTooSmall Error = "amount_too_small"
	// ErrRoundingNecessary: Unnecessary rounding and the result is inexact.
	ErrRoundingNecessary Error = "rounding_necessary"
	// ErrInvalidRate: a rate or per that isn't a positive decimal.
	ErrInvalidRate Error = "invalid_rate"
	// ErrCurrencyMismatch: the rate's currencies don't match the conversion.
	ErrCurrencyMismatch Error = "currency_mismatch"
	// ErrRefundExceedsPaid: the refund would exceed the base total.
	ErrRefundExceedsPaid Error = "refund_exceeds_paid"
	// ErrRateNotFound: no rate for the pair.
	ErrRateNotFound Error = "rate_not_found"
	// ErrOverflow: the numbers are too large to convert exactly.
	ErrOverflow Error = "overflow"
)

// Error is the wire code.
func (e Error) Error() string { return string(e) }

// Code is the wire code (amount_too_small, …).
func (e Error) Code() string { return string(e) }

// Gateway is the error as egypay's fx error (code fx with this FX code).
func (e Error) Gateway() *gateway.Error { return gateway.ErrFx(string(e)) }

// ---- exact arithmetic --------------------------------------------------------------------------

// The arithmetic mirrors the reference's 128-bit checked integers: any intermediate value outside
// that range is an overflow.
var (
	maxI128 = new(big.Int).Sub(new(big.Int).Lsh(big.NewInt(1), 127), big.NewInt(1))
	minI128 = new(big.Int).Neg(new(big.Int).Lsh(big.NewInt(1), 127))
)

func inI128(v *big.Int) bool { return v.Cmp(maxI128) <= 0 && v.Cmp(minI128) >= 0 }

func checkedMul(a, b *big.Int) (*big.Int, error) {
	out := new(big.Int).Mul(a, b)
	if !inI128(out) {
		return nil, ErrOverflow
	}
	return out, nil
}

func pow10(exponent uint64) (*big.Int, error) {
	if exponent > 38 {
		return nil, ErrOverflow
	}
	return new(big.Int).Exp(big.NewInt(10), new(big.Int).SetUint64(exponent), nil), nil
}

// decimal is mantissa × 10^-scale.
type decimal struct {
	mantissa *big.Int
	scale    uint64
}

// parseDecimal accepts -?digits[.digits] (either side may be empty, not both).
func parseDecimal(text string) (decimal, bool) {
	text = strings.TrimSpace(text)
	negative := false
	if rest, ok := strings.CutPrefix(text, "-"); ok {
		negative, text = true, rest
	}
	whole, fraction, _ := strings.Cut(text, ".")
	if whole == "" && fraction == "" {
		return decimal{}, false
	}
	mantissa := new(big.Int)
	ten := big.NewInt(10)
	for _, c := range whole + fraction {
		if c < '0' || c > '9' {
			return decimal{}, false
		}
		mantissa.Mul(mantissa, ten)
		mantissa.Add(mantissa, big.NewInt(int64(c-'0')))
		if !inI128(mantissa) {
			return decimal{}, false
		}
	}
	if negative {
		mantissa.Neg(mantissa)
	}
	return decimal{mantissa: mantissa, scale: uint64(len(fraction))}, true
}

func gcd(a, b *big.Int) *big.Int {
	out := new(big.Int).GCD(nil, nil, new(big.Int).Abs(a), new(big.Int).Abs(b))
	if out.Sign() == 0 {
		return big.NewInt(1)
	}
	return out
}

type frac struct{ n, d *big.Int }

func reduce(n, d *big.Int) frac {
	g := gcd(n, d)
	rn, rd := new(big.Int).Quo(n, g), new(big.Int).Quo(d, g)
	if rd.Sign() < 0 {
		rn.Neg(rn)
		rd.Neg(rd)
	}
	return frac{rn, rd}
}

// mulFrac multiplies two reduced fractions, reducing crosswise first to stay in range.
func mulFrac(a, b frac) (frac, error) {
	g1 := gcd(a.n, b.d)
	g2 := gcd(b.n, a.d)
	n, err := checkedMul(new(big.Int).Quo(a.n, g1), new(big.Int).Quo(b.n, g2))
	if err != nil {
		return frac{}, err
	}
	d, err := checkedMul(new(big.Int).Quo(a.d, g2), new(big.Int).Quo(b.d, g1))
	if err != nil {
		return frac{}, err
	}
	return reduce(n, d), nil
}

// round rounds numerator / denominator (denominator > 0) to an integer.
func round(numerator, denominator *big.Int, mode Rounding) (*big.Int, error) {
	quotient, remainder := new(big.Int).DivMod(numerator, denominator, new(big.Int)) // Euclidean: floor
	if remainder.Sign() == 0 {
		return quotient, nil
	}
	negative := numerator.Sign() < 0
	ceiling := new(big.Int).Add(quotient, big.NewInt(1))
	towardZero, away := quotient, ceiling
	if negative {
		towardZero, away = ceiling, quotient
	}
	half := new(big.Int).Lsh(remainder, 1).Cmp(denominator)
	switch mode {
	case Floor:
		return quotient, nil
	case Ceiling:
		return ceiling, nil
	case Down:
		return towardZero, nil
	case Up:
		return away, nil
	case Unnecessary:
		return nil, ErrRoundingNecessary
	}
	switch {
	case half < 0:
		return quotient, nil
	case half > 0:
		return ceiling, nil
	}
	switch mode {
	case HalfUp:
		return away, nil
	case HalfDown:
		return towardZero, nil
	}
	if quotient.Bit(0) == 0 {
		return quotient, nil
	}
	return ceiling, nil
}

// ---- rates -------------------------------------------------------------------------------------

// Rate is an exchange rate: Rate / Per units of To per unit of From, as exact decimal strings.
type Rate struct {
	// From is the currency converted from.
	From gateway.Currency `json:"from"`
	// To is the currency converted to.
	To gateway.Currency `json:"to"`
	// Rate is the units of To…
	Rate string `json:"rate"`
	// Per is …per this many units of From.
	Per string `json:"per"`
	// On is the day the rate applies to (YYYY-MM-DD), when the source says.
	On *string `json:"on,omitempty"`
	// Provider is where it came from (static, a provider name).
	Provider string `json:"provider"`
}

// NewRate is rate units of to per per units of from (provider "static"); invalid_rate when either
// isn't a positive decimal.
func NewRate(from, to gateway.Currency, rate, per string) (Rate, error) {
	r := Rate{From: from, To: to, Rate: rate, Per: per, Provider: "static"}
	if _, err := r.ratio(); err != nil {
		return Rate{}, err
	}
	return r, nil
}

// IdentityRate is the identity rate of a currency.
func IdentityRate(currency gateway.Currency) Rate {
	return Rate{From: currency, To: currency, Rate: "1", Per: "1", Provider: "identity"}
}

// Inverse is the same rate the other way round (exact: Rate and Per swap).
func (r Rate) Inverse() Rate {
	return Rate{From: r.To, To: r.From, Rate: r.Per, Per: r.Rate, On: r.On, Provider: r.Provider}
}

// WithProvider sets the provider name.
func (r Rate) WithProvider(provider string) Rate { r.Provider = provider; return r }

// WithDay sets the day the rate applies to.
func (r Rate) WithDay(day string) Rate { r.On = &day; return r }

// ratio is rate / per, reduced.
func (r Rate) ratio() (frac, error) {
	rate, ok1 := parseDecimal(r.Rate)
	per, ok2 := parseDecimal(r.Per)
	if !ok1 || !ok2 || rate.mantissa.Sign() <= 0 || per.mantissa.Sign() <= 0 {
		return frac{}, ErrInvalidRate
	}
	// rate.m / 10^rs ÷ (per.m / 10^ps) = rate.m × 10^ps / (per.m × 10^rs)
	ps, err := pow10(per.scale)
	if err != nil {
		return frac{}, err
	}
	rs, err := pow10(rate.scale)
	if err != nil {
		return frac{}, err
	}
	n, err := checkedMul(rate.mantissa, ps)
	if err != nil {
		return frac{}, err
	}
	d, err := checkedMul(per.mantissa, rs)
	if err != nil {
		return frac{}, err
	}
	return reduce(n, d), nil
}

func toInt64(v *big.Int) (int64, error) {
	if !v.IsInt64() {
		return 0, ErrOverflow
	}
	return v.Int64(), nil
}

// Convert converts base with rate into rate.To, rounding once to a multiple of step (the
// gateway's granularity, at least 1), with an optional markup in basis points applied before the
// rounding.
//
// Errors (Error): currency_mismatch (the rate isn't from the base currency), invalid_rate,
// rounding_necessary, amount_too_small (a positive amount that rounds to zero), overflow.
func Convert(base gateway.Money, rate Rate, rounding Rounding, markupBps uint32, step int64) (gateway.Money, error) {
	if rate.From != base.Currency {
		return gateway.Money{}, ErrCurrencyMismatch
	}
	var ratio frac
	if rate.From == rate.To && rate.Rate == rate.Per {
		ratio = frac{big.NewInt(1), big.NewInt(1)}
	} else {
		var err error
		if ratio, err = rate.ratio(); err != nil {
			return gateway.Money{}, err
		}
	}
	shift := rate.To.Exponent() - base.Currency.Exponent()
	abs := shift
	if abs < 0 {
		abs = -abs
	}
	power, err := pow10(uint64(abs))
	if err != nil {
		return gateway.Money{}, err
	}
	scale := frac{power, big.NewInt(1)}
	if shift < 0 {
		scale = frac{big.NewInt(1), power}
	}
	markup := reduce(big.NewInt(10_000+int64(markupBps)), big.NewInt(10_000))
	if step < 1 {
		step = 1
	}
	exact := frac{big.NewInt(base.Minor), big.NewInt(1)}
	for _, factor := range []frac{ratio, scale, markup, {big.NewInt(1), big.NewInt(step)}} {
		if exact, err = mulFrac(exact, factor); err != nil {
			return gateway.Money{}, err
		}
	}
	units, err := round(exact.n, exact.d, rounding)
	if err != nil {
		return gateway.Money{}, err
	}
	minor, err := checkedMul(units, big.NewInt(step))
	if err != nil {
		return gateway.Money{}, err
	}
	if base.Minor > 0 && minor.Sign() < 1 {
		return gateway.Money{}, ErrAmountTooSmall
	}
	out, err := toInt64(minor)
	if err != nil {
		return gateway.Money{}, err
	}
	return gateway.NewMoney(out, rate.To), nil
}

// RoundToStep rounds an amount already in its currency to a multiple of step (half up). Used for
// surcharged totals in a currency whose gateway takes only multiples of a step.
func RoundToStep(amount gateway.Money, step int64) gateway.Money {
	if step < 1 {
		step = 1
	}
	if amount.Minor%step == 0 {
		return amount
	}
	units, err := round(big.NewInt(amount.Minor), big.NewInt(step), HalfUp)
	if err != nil {
		units = big.NewInt(amount.Minor / step)
	}
	minor, err := toInt64(new(big.Int).Mul(units, big.NewInt(step)))
	if err != nil {
		minor = amount.Minor
	}
	return gateway.NewMoney(minor, amount.Currency)
}

// RefundShare is the presentment share of a refund given in the base currency, rounded
// cumulatively so many small refunds never exceed the presentment total and the refund that
// completes the base total refunds exactly the remainder:
//
//	cumulative_after   = round_half_up((base_refunded_before + base_refund) × presentment_total / base_total)
//	presentment_refund = cumulative_after − presentment_refunded_before
//
// Errors (Error): currency_mismatch (the refund or the refunded amounts aren't in the quote's
// currencies), refund_exceeds_paid, overflow.
func RefundShare(baseTotal, presentmentTotal, baseRefund, baseRefundedBefore, presentmentRefundedBefore gateway.Money) (gateway.Money, error) {
	if baseRefund.Currency != baseTotal.Currency ||
		baseRefundedBefore.Currency != baseTotal.Currency ||
		presentmentRefundedBefore.Currency != presentmentTotal.Currency {
		return gateway.Money{}, ErrCurrencyMismatch
	}
	after := new(big.Int).Add(big.NewInt(baseRefundedBefore.Minor), big.NewInt(baseRefund.Minor))
	if baseRefund.Minor <= 0 || after.Cmp(big.NewInt(baseTotal.Minor)) > 0 || baseTotal.Minor <= 0 {
		return gateway.Money{}, ErrRefundExceedsPaid
	}
	product, err := checkedMul(after, big.NewInt(presentmentTotal.Minor))
	if err != nil {
		return gateway.Money{}, err
	}
	cumulative, err := round(product, big.NewInt(baseTotal.Minor), HalfUp)
	if err != nil {
		return gateway.Money{}, err
	}
	share := new(big.Int).Sub(cumulative, big.NewInt(presentmentRefundedBefore.Minor))
	if share.Sign() < 0 {
		return gateway.Money{}, ErrRefundExceedsPaid
	}
	out, err := toInt64(share)
	if err != nil {
		return gateway.Money{}, err
	}
	return gateway.NewMoney(out, presentmentTotal.Currency), nil
}

// ---- rate sources ------------------------------------------------------------------------------

// RateSource is where exchange rates come from. on is the UTC day the quote is made
// (YYYY-MM-DD); a source returns its latest rate on or before it. A nil rate means it has no rate
// for the pair.
type RateSource interface {
	Rate(ctx context.Context, from, to gateway.Currency, on string) (*Rate, error)
}

// StaticRates are rates set in code or configuration. A pair is found directly or inverted
// exactly.
type StaticRates struct {
	rates []Rate
}

// NewStaticRates is an empty set of rates.
func NewStaticRates() *StaticRates { return &StaticRates{} }

// With adds a rate.
func (s *StaticRates) With(rate Rate) *StaticRates {
	s.rates = append(s.rates, rate)
	return s
}

// ParseStaticRates parses EGYPAY_FX_RATES-style text: EGP:USD=1/48.25,EGP:SAR=1/13.10
// (from:to=rate/per, /per optional).
func ParseStaticRates(text string) (*StaticRates, error) {
	rates := NewStaticRates()
	for _, entry := range strings.Split(text, ",") {
		entry = strings.TrimSpace(entry)
		if entry == "" {
			continue
		}
		malformed := gateway.ErrConfig("malformed exchange rate `%s`", entry)
		pair, value, ok := strings.Cut(entry, "=")
		if !ok {
			return nil, malformed
		}
		fromText, toText, ok := strings.Cut(pair, ":")
		if !ok {
			return nil, malformed
		}
		rate, per, ok := strings.Cut(value, "/")
		if !ok {
			rate, per = value, "1"
		}
		from, err := gateway.ParseCurrency(strings.TrimSpace(fromText))
		if err != nil {
			return nil, err
		}
		to, err := gateway.ParseCurrency(strings.TrimSpace(toText))
		if err != nil {
			return nil, err
		}
		r, err := NewRate(from, to, strings.TrimSpace(rate), strings.TrimSpace(per))
		if err != nil {
			return nil, err.(Error).Gateway()
		}
		rates.With(r)
	}
	return rates, nil
}

// Find is the rate for a pair, without I/O: the identity, the latest direct rate, else the
// latest reverse rate inverted.
func (s *StaticRates) Find(from, to gateway.Currency) *Rate {
	if from == to {
		r := IdentityRate(from)
		return &r
	}
	for i := len(s.rates) - 1; i >= 0; i-- {
		if s.rates[i].From == from && s.rates[i].To == to {
			r := s.rates[i]
			return &r
		}
	}
	for i := len(s.rates) - 1; i >= 0; i-- {
		if s.rates[i].From == to && s.rates[i].To == from {
			r := s.rates[i].Inverse()
			return &r
		}
	}
	return nil
}

// Rates is every rate.
func (s *StaticRates) Rates() []Rate { return s.rates }

// Rate implements RateSource.
func (s *StaticRates) Rate(_ context.Context, from, to gateway.Currency, _ string) (*Rate, error) {
	return s.Find(from, to), nil
}

// Rates is the registered rate source (none by default: only currency "base" routes work then).
type Rates struct {
	source RateSource
}

// NewRates uses source.
func NewRates(source RateSource) Rates { return Rates{source: source} }

// IsAvailable reports whether a source is registered.
func (r Rates) IsAvailable() bool { return r.source != nil }

// Rate is the rate for a pair (the identity without a source when the currencies are equal).
func (r Rates) Rate(ctx context.Context, from, to gateway.Currency, on string) (*Rate, error) {
	if from == to {
		rate := IdentityRate(from)
		return &rate, nil
	}
	if r.source == nil {
		return nil, nil
	}
	return r.source.Rate(ctx, from, to, on)
}

// Settings are the FX settings: rounding, markup, quote lifetime.
type Settings struct {
	// Rounding is the one rounding (EGYPAY_FX_ROUNDING, default half_up).
	Rounding Rounding `json:"rounding"`
	// MarkupBps is a spread in basis points added before the rounding (EGYPAY_FX_MARKUP_BPS,
	// default 0). A route rule's markup_bps replaces it for the candidates it routes.
	MarkupBps uint32 `json:"markup_bps"`
	// QuoteTTLSeconds is how long a quote's rate is locked (EGYPAY_FX_QUOTE_TTL, default 1800).
	QuoteTTLSeconds int64 `json:"quote_ttl_seconds"`
}

// DefaultSettings are half_up, no markup and a 30-minute quote lifetime.
func DefaultSettings() Settings {
	return Settings{Rounding: HalfUp, MarkupBps: 0, QuoteTTLSeconds: 30 * 60}
}

// RateTable is a table of rates by (from, to), as used by an evaluation.
type RateTable struct {
	rates map[[2]gateway.Currency]Rate
}

// NewRateTable is a table of rates; a later rate for the same pair replaces an earlier one.
func NewRateTable(rates ...Rate) *RateTable {
	t := &RateTable{rates: map[[2]gateway.Currency]Rate{}}
	for _, r := range rates {
		t.Insert(r)
	}
	return t
}

// Insert adds a rate.
func (t *RateTable) Insert(rate Rate) {
	if t.rates == nil {
		t.rates = map[[2]gateway.Currency]Rate{}
	}
	t.rates[[2]gateway.Currency{rate.From, rate.To}] = rate
}

// Find is the rate for a pair: direct, inverted, or the identity.
func (t *RateTable) Find(from, to gateway.Currency) *Rate {
	if from == to {
		r := IdentityRate(from)
		return &r
	}
	if r, ok := t.rates[[2]gateway.Currency{from, to}]; ok {
		return &r
	}
	if r, ok := t.rates[[2]gateway.Currency{to, from}]; ok {
		inv := r.Inverse()
		return &inv
	}
	return nil
}

// IsEmpty reports whether there are no rates.
func (t *RateTable) IsEmpty() bool { return len(t.rates) == 0 }
