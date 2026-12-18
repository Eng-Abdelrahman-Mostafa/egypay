# Routing rules, currencies and the customer's country

egypay 0.3 can choose the gateway, and the currency it charges in, from rules: "Egyptian customers
pay Paymob or Kashier in EGP; everyone else pays Stripe in USD; never offer PayPal to top-ups". This
document is the reference for the rules, where they come from, how they are evaluated, how amounts
are converted and how the decision is explained. The language-neutral parts (rule documents, the
evaluation input, exact conversion) are pinned by the JSON Schemas in `spec/schemas/` and the
conformance vectors in `spec/vectors/egypay/`.

**No rules, no change.** Without a single rule, routing behaves exactly as in 0.2 (the settings
route, then every configured gateway in the base currency). A test pins this.

## Contents

- [Where rules come from](#where-rules-come-from)
- [The rule document](#the-rule-document)
- [Evaluation](#evaluation)
- [The customer's country](#the-customers-country)
- [Multi-currency](#multi-currency)
- [The decision and its trace](#the-decision-and-its-trace)
- [Using rules](#using-rules)
- [Validation, simulation, export](#validation-simulation-export)
- [Admin routes](#admin-routes)
- [Conformance vectors](#conformance-vectors)

## Where rules come from

| Source | Owner | How |
| --- | --- | --- |
| Code | central or a tenant | `egypay.set_rules_sources(RulesSources::new().with(StaticRules::new().central(set)))` |
| Configuration | central | `EGYPAY_ROUTING_RULES` (a rule-set JSON document) or `EGYPAY_ROUTING_RULES_PATH` (a file). An unreadable document fails closed: every rules-routed checkout errors until it is fixed. |
| Settings | central and each tenant | the `routing_rules` key of the `egypay` settings group (`spatie/laravel-settings` layout), read through the same settings providers as the 0.2 route |
| Table | central and each tenant | `payment_routing_rules`, one row per rule, when `EGYPAY_ROUTING_RULES_TABLE=true` |

Sources are read in that order. Within one owner, a later source's rule replaces an earlier
source's rule with the same `id`.

### Layering

Central rules and a tenant's rules are merged into one ordered list:

1. **locked central rules** (a central rule with `"locked": true`): a tenant can neither replace nor
   disable them; a tenant rule with a locked id is ignored (and reported as
   `locked_override_ignored`);
2. **the tenant's rules**;
3. **unlocked central rules**: a tenant may replace one by reusing its `id`, or turn it off with a
   patch `{"id": "…", "enabled": false}`.

Inside each group, a higher `priority` runs first, then source order. The merged list, the default
route and the format version are hashed (SHA-256 over a canonical JSON form) into `rules_hash`,
stored with every decision.

There is no rules cache: rules are read when a decision is made (once per intent, see below), so a
change applies to the next intent.

## The rule document

```json
{
  "version": "1",
  "rules": [
    { "id": "sanctions", "kind": "constrain", "locked": true,
      "when": { "all": [ { "attr": "customer.country", "op": "in", "values": ["XX"] } ] },
      "then": { "allow_only": [] } },
    { "id": "egypt", "kind": "route",
      "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
      "then": { "gateways": [ { "gateway": "paymob" }, { "gateway": "kashier" } ], "currency": "base" } },
    { "id": "world", "kind": "route", "priority": "-1",
      "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
      "then": { "gateways": [ { "gateway": "stripe", "currency": "USD" },
                              { "gateway": "paypal", "currency": "USD" } ],
                "country_sensitive": true, "markup_bps": "150" } },
    { "id": "no-paypal-top-ups", "kind": "constrain",
      "when": { "all": [ { "attr": "purpose", "op": "eq", "value": "top_up" } ] },
      "then": { "deny": ["paypal"] } }
  ],
  "default": { "use": "settings_route" }
}
```

Integers that can exceed 2^53 (priorities, minor amounts, basis points) are decimal strings.

- **`route`** rules pick the gateways: the first matching route rule decides, in its order. A route
  can name each gateway's presentment `currency` (`"base"`, `"local"` for the country's currency,
  or a code), a `currency_fallback`, the `methods` offered through it and a `label`; `fallback:
  "default"` adds the default route after it; `picker` says what the picker shows (`listed`, or
  `listed_then_configured` as in 0.2).
- **`constrain`** rules apply on top of the route, every matching one: `deny`, `allow_only`,
  `methods`, `deny_methods`, a forced `currency`, a `surcharge` replacing the fee schedule's, and
  `tags`.
- **`default`**: what happens when no route rule matches: `settings_route` (0.2), fixed
  `gateways`, or `none` (no gateway: `Error::NoGateway`).
- **`markup_bps`** (on a route rule): an exchange spread added before rounding, for that route's
  conversions (default: `EGYPAY_FX_MARKUP_BPS`, itself `0`).

### Attributes and operators

Attributes: `customer.country`, `customer.id`, `customer.groups`, `customer.returning`,
`billing.country`, `ip.country`, `ip.anonymous`, `phone.country`, `currency`, `amount`, `methods`,
`scope`, `tenant.id`, `tenant.plan`, `tenant.type`, `channel`, `purpose`, `on_behalf_of`,
`metadata.<key>`, `now`.

Operators: `eq`, `ne`, `in`, `not_in`, `intersects`, `disjoint`, `contains_all` (sets),
`between` (amounts, with `min`/`max` in a named currency), `exists`, `missing`, `any`, and `time`
(`now` within `days`/`from`/`to` in a time zone). Conditions nest with `all`, `any` and `not`.

**An attribute that isn't known makes every operator false except `missing`.** A customer whose
country is unknown matches neither `"eq": "EG"` nor `"ne": "EG"`; route that case explicitly with
`missing` (or let the default route take it). `not` around a condition on an optional attribute is
true when the attribute is missing, which is rarely what was meant: validation warns about it.

## Evaluation

The evaluation is a pure function of the merged rules, the context and the gateway facts:

1. resolve the customer's country (below);
2. take the first matching route rule (or the default route) and its gateways, in order;
3. apply every matching constraint;
4. drop what can't take the payment, each with a reason from a closed list: `denied_by:<rule>`,
   `not_in_allow_only`, `not_configured`, `disabled`, `circuit_open`,
   `currency_unsupported:<CUR>`, `method_unavailable`, `below_minimum`, `above_maximum`,
   `rate_not_found`, `amount_too_small`;
5. convert the amount for each remaining candidate (below).

A gateway's facts are its configuration (`currencies`, `methods`, `min_minor`/`max_minor` in
`limits_currency`, `enabled`), its circuit, and what the driver declares: the currencies it can
present and the documented minimums (Stripe: 0.50 USD/EUR, 0.30 GBP, 2.00 AED), and the
granularity of each currency (PayPal charges HUF and TWD in whole units). Existing Egyptian drivers
keep 0.2's behaviour: they are not restricted to EGP unless you configure `currencies`.

## The customer's country

Country signals, in order of precedence (configurable per context): the **explicit** country you
pass (`customer.country`, or `RoutingContext::country`), the **billing** country, the country of
the **phone** number's calling code, and the **IP** country. `CountrySignals::from_headers` reads
an edge's country header (Cloudflare `CF-IPCountry`, …) only when you declare that edge
(`TrustedEdge`): any client can send those headers to a server that isn't behind it. `XX` and `T1`
(unknown, Tor) are treated as unknown; an anonymous IP is exposed as `ip.anonymous`.

The resolved country, its source and every signal are kept in the trace.

**Risks.** None of these signals is proof. A billing address is typed by the customer; an IP is a
VPN away; a phone number can be foreign. Rules that make a payment cheaper or easier by country
invite customers to claim the better country. Two safeguards:

- mark such route rules `country_sensitive`; after payment, the card's country reported by the
  provider (Stripe's card country, PayPal's payer country) is compared with the routed country,
  and a mismatch flags the payment `needs_review` (`country_mismatch: routed EG, card DE`) and
  dispatches `PaymentNeedsReview`. The payment itself is not reversed;
- don't use the IP alone for anything that matters.

## Multi-currency

The **base** amount is the intent's (what the order costs, in your currency). An attempt may be
charged in another **presentment** currency at a converted amount:

```text
exact  = base_minor × rate / per × 10^(exponent(to) − exponent(from)) × (10000 + markup_bps) / 10000
amount = round(exact / step) × step
```

- The arithmetic is exact (decimal strings, rational intermediate), with **one** rounding at the
  end: half-up by default (`EGYPAY_FX_ROUNDING`), to the gateway's step for that currency.
- A positive amount that rounds to zero is an error (`amount_too_small`), never a free payment.
- **The rate is locked per intent** for `EGYPAY_FX_QUOTE_TTL` seconds (default 1800, 30 minutes):
  each (intent, presentment currency) gets a quote row (`payment_fx_quotes`) holding the rate, the
  markup and the converted amount; every attempt in that currency within the window uses it, and
  the webhook's amount is checked against the attempt's presentment amount. After the window a new
  quote generation is made for new attempts; existing attempts keep theirs.
- Refunds are in the presentment currency; `Payments::refund_in_base(reference, base_amount, …)`
  refunds a share of the base amount through the attempt's locked quote.
- The settled amount the provider reports (net of its fees, possibly in your account's currency)
  is recorded in `settled`, and what the customer paid in their own currency, when the provider
  converted it, in `customer_paid`. Neither is used to decide whether the payment is paid.

Rates come from a `RateSource`: `StaticRates` (`EGYPAY_FX_RATES=USD:EGP=48.25,SAR:EGP=13.10`,
either direction is derived), or, with the `money` feature, `MoneyRates` over any
laravel-rust-moneyable rate provider. Install one with `egypay.set_rates(Rates::new(source))`.

**Provider-side conversion.** Stripe's Adaptive Pricing may show the customer a local price and
convert at Stripe's rate; egypay still charges and checks the presentment amount it sent. Set the
Stripe option `adaptive_pricing=false` to turn it off for egypay's sessions.

## The decision and its trace

Every decision records: the matched route rule and constraints, the candidates in order with
their currency, converted amount, rate and quote, the dropped gateways with their reasons, the
resolved country with its signals, the redacted context, and a step-by-step trace of every rule
(each condition with the attribute's actual value and the result). It is stored on the intent
(`payment_intents.routing_decision`, with `rules_hash` and `country`) and returned by
`Payments::decision(reference)`. Each attempt records the rule that routed it
(`payment_transactions.routing_rule`), its base amount and its quote.

A decision is made once per intent, the first time it's needed. `refresh_decision` re-decides an
intent with no attempt in doubt. Intents opened before 0.3 are decided when they are next used.

## Using rules

```rust,no_run
use egypay::{CheckoutRequest, Money, Payments, Selection};
use egypay::routing::{CountrySignals, RoutingContext};

# async fn example() -> egypay::Result<()> {
let payments = Payments::current().await?;
let mut request = CheckoutRequest::new(Money::egp(1_000_00)).idempotency_key("order-1042");
request.customer.country = Some("DE".into());

// One step: the first usable candidate, with 0.2's failover rules.
let started = payments.checkout_routed(request.clone(), None).await?;

// Or with more context:
let context = RoutingContext::from_request(&request)
    .country_signals(CountrySignals::default().billing("DE").ip("FR"))
    .channel("web")
    .purpose("course");
let started = payments.checkout_routed_with(request.clone(), context).await?;

// Two steps: the picker shows only what the decision allows, in its currencies.
let intent = payments.create_intent(request).await?;
for option in payments.options(&intent.reference).await? {
    // option.total is in the option's presentment currency; option.base_amount and
    // option.rate say how it was converted.
}
let started = payments.execute(&intent.reference, Selection::new("stripe")).await?;
# Ok(())
# }
```

`execute` refuses a gateway the decision doesn't allow (`Error::NotAllowed`, HTTP 403 from your
handler) and one it dropped (`Error::Unavailable`). A direct `checkout("stripe", …)` is not
routed: it runs on the gateway you name, in the request's currency.

## Validation, simulation, export

- `egypay:routing:validate [--tenant=ID | --all-tenants]` (or `Payments::validate_routing_rules`)
  checks the merged rules against each owner's live gateways: schema errors, duplicate ids,
  unknown attributes, operators or gateways, invalid countries, currencies or time zones, empty
  ranges, a fixed presentment currency a gateway can't take, a method it doesn't offer, a needed
  conversion without a rate source, fixed fees without a currency, empty routes; and warnings
  (gateways not configured for this owner, unreachable rules, conflicting currencies, ignored
  overrides of locked rules, `not` on optional attributes, no catch-all with `default: none`).
- `egypay:routing:simulate --amount 1500.00 --currency EGP --country SA --group vip --channel web`
  (or `Payments::simulate`) shows the decision without writing anything; `--json` prints the whole
  decision with its trace.
- `egypay:routing:export [--tenant=ID]` (or `Payments::export_routing_rules`) prints the rule set
  that routes exactly as the current route does (one catch-all route rule, `listed_then_configured`):
  a starting point for an admin screen.
- `Payments::put_routing_rule` / `delete_routing_rule` write the rules table, validating first; a
  rule with errors is not stored.

## Admin routes

Off unless `EGYPAY_ROUTING_ADMIN_ROUTES=true`, and even then every request is refused (403) until
the application installs a gate. egypay has no notion of users; the gate decides, from the request
(method, action, tenant, headers), and returns the actor's name or `None`:

```rust,no_run
# fn setup(egypay: &egypay::Egypay) {
egypay.set_routing_admin_gate(|request: egypay::routing_admin::AdminRequest| async move {
    // check your session or token here
    (request.header("authorization") == Some("Bearer …")).then(|| "ops@example.com".to_owned())
});
# }
```

| Route | Purpose |
| --- | --- |
| `POST /{prefix}/routing/simulate/{tenant?}` | a decision for a routing context document (`spec/schemas/routing-context.schema.json`) |
| `POST /{prefix}/routing/validate/{tenant?}` | a report for a rule-set document, or for the owner's merged rules with an empty body |
| `GET /{prefix}/routing/rules/{tenant?}` | the owner's merged rules, in evaluation order |
| `PUT /{prefix}/routing/rules/{id}/{tenant?}` | store one rule in the rules table (validated first; `position` optional); the actor is recorded in `updated_by` |

## Conformance vectors

`spec/vectors/egypay/` holds JSON test vectors that any implementation must pass: routing
evaluation, merging, validation, refiltering and country resolution (`routing/`), exact conversion
and refund shares (`fx/`), and the Stripe and PayPal webhook signatures (`signature/`). Each file
names its `operation`; each case has an `input` and an `expected`. Time-dependent cases carry their
own `now`. The PayPal signature cases use a self-signed test certificate
(`spec/fixtures/paypal/test-cert.pem`) whose private key was discarded after signing, so they prove
the algorithm and the certificate-URL checks, not PayPal's own keys. `spec/tools/generate_vectors.py`
regenerates the expected values of the conversion vectors with Python's `fractions`, independently
of the Rust code. The Rust suite runs every file (`tests/conformance.rs`).
