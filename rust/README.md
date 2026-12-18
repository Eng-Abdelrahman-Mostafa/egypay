<p align="center">
  <img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/cover.png" alt="egypay cover" width="640">
</p>

# egypay

[![crates.io](https://img.shields.io/crates/v/egypay.svg)](https://crates.io/crates/egypay)
[![docs.rs](https://img.shields.io/docsrs/egypay)](https://docs.rs/egypay)
[![Rust](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/rust.yml/badge.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/rust.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/LICENSE)

The Rust implementation of [egypay](https://github.com/Eng-Abdelrahman-Mostafa/egypay), for
[laravel-rust](https://crates.io/crates/laravel-rust). PHP (Laravel) and Go (Laravel Go) ports of the
same [specification](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/spec) live in the
same repository and share its database schema.

## Support

egypay is free and MIT-licensed. If it saves you time, you can support its development:

<p>
  <a href="https://mostafawave675.gumroad.com/l/hodmrb"><img alt="One-time support on Gumroad" src="https://img.shields.io/badge/One--time_support-Pay_what_you_want-ff90e8?style=for-the-badge&logo=gumroad&logoColor=black"></a>
  <a href="https://mostafawave675.gumroad.com/l/avbnlr"><img alt="Monthly sponsorship on Gumroad" src="https://img.shields.io/badge/Monthly_sponsor-From_%245%2Fmonth-ff90e8?style=for-the-badge&logo=gumroad&logoColor=black"></a>
</p>

- [One-time contribution](https://mostafawave675.gumroad.com/l/hodmrb): pay what you want.
- [Monthly sponsorship](https://mostafawave675.gumroad.com/l/avbnlr): Supporter $5, Backer $15 or Sponsor $50 a month.

## Supported gateways

Gateways (each one is a driver):

<table>
  <tr>
    <td align="center"><a href="https://paymob.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/paymob.png" alt="Paymob" height="40"></a><br><sub><a href="https://paymob.com">Paymob</a></sub></td>
    <td align="center"><a href="https://www.fawry.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/fawry.png" alt="Fawry" height="40"></a><br><sub><a href="https://www.fawry.com">Fawry</a></sub></td>
    <td align="center"><a href="https://www.kashier.io"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/kashier.png" alt="Kashier" height="40"></a><br><sub><a href="https://www.kashier.io">Kashier</a></sub></td>
    <td align="center"><a href="https://geidea.net"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/geidea.png" alt="Geidea" height="40"></a><br><sub><a href="https://geidea.net">Geidea</a></sub></td>
  </tr>
  <tr>
    <td align="center"><a href="https://paysky.io"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/paysky.png" alt="PaySky" height="40"></a><br><sub><a href="https://paysky.io">PaySky</a></sub></td>
    <td align="center"><a href="https://opaycheckout.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/opay.png" alt="OPay" height="40"></a><br><sub><a href="https://opaycheckout.com">OPay</a></sub></td>
    <td align="center"><a href="https://fawaterak.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/fawaterak.png" alt="Fawaterak" height="40"></a><br><sub><a href="https://fawaterak.com">Fawaterak</a></sub></td>
    <td align="center"><a href="https://paytabs.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/paytabs.png" alt="PayTabs" height="40"></a><br><sub><a href="https://paytabs.com">PayTabs</a></sub></td>
  </tr>
  <tr>
    <td align="center"><a href="https://xpay.app"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/xpay.png" alt="XPay" height="40"></a><br><sub><a href="https://xpay.app">XPay</a></sub></td>
    <td align="center"><a href="https://www.myfatoorah.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/myfatoorah.png" alt="MyFatoorah" height="40"></a><br><sub><a href="https://www.myfatoorah.com">MyFatoorah</a></sub></td>
  </tr>
</table>

International gateways, for merchants whose account is with them (see
[Stripe and PayPal from Egypt](#stripe-and-paypal-from-egypt)):

<table>
  <tr>
    <td align="center"><a href="https://stripe.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/stripe.png" alt="Stripe" height="40"></a><br><sub><a href="https://stripe.com">Stripe</a></sub></td>
    <td align="center"><a href="https://www.paypal.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/paypal.png" alt="PayPal" height="40"></a><br><sub><a href="https://www.paypal.com">PayPal</a></sub></td>
  </tr>
</table>

Payment methods reachable through those gateways:

<table>
  <tr>
    <td align="center"><a href="https://meeza-eg.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/meeza.png" alt="Meeza" height="40"></a><br><sub><a href="https://meeza-eg.com">Meeza</a></sub></td>
    <td align="center"><a href="https://valugroup.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/valu.png" alt="valU" height="40"></a><br><sub><a href="https://valugroup.com">valU</a></sub></td>
    <td align="center"><a href="https://www.aman.eg"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/aman.png" alt="Aman" height="40"></a><br><sub><a href="https://www.aman.eg">Aman</a></sub></td>
    <td align="center"><a href="https://e-masary.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/masary.png" alt="Masary" height="40"></a><br><sub><a href="https://e-masary.com">Masary</a></sub></td>
  </tr>
  <tr>
    <td align="center"><a href="https://www.instapay.eg"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/instapay.png" alt="InstaPay" height="40"></a><br><sub><a href="https://www.instapay.eg">InstaPay</a></sub></td>
    <td align="center"><a href="https://www.apple.com/apple-pay/"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/apple-pay.png" alt="Apple Pay" height="40"></a><br><sub><a href="https://www.apple.com/apple-pay/">Apple Pay</a></sub></td>
  </tr>
</table>

Cards and mobile wallets are supported too, including [Vodafone Cash](https://web.vodafone.com.eg/en/vodafone-cash),
Orange Cash, e& money and WE Pay; see [Drivers](#drivers) for which gateway offers which method.

## Overview

Egyptian and international online payments for [Laravel Rust](https://crates.io/crates/laravel-rust)
behind one interface: Paymob, Fawry, Kashier, Geidea, PaySky, OPay, Fawaterak, PayTabs Egypt, XPay
and MyFatoorah, plus Stripe and PayPal. Routing rules choose the gateway and the currency per
customer (country, amount, group, channel…), with exchange rates locked per payment and a stored
"why this gateway" trace. Checkout,
inquiry, refunds, voids and captures; a primary gateway with safe failover and a payment picker;
signed webhooks that fail closed and settle exactly once; stored, idempotent transactions; events
through an outbox; fees and surcharges; central, per-tenant and on-behalf-of payments; merchant
accounts from code, the environment or a `spatie/laravel-settings` table; saved cards; a payouts
interface; and a fake driver with fixtures for your tests.

Upgrading from 0.2? See [the upgrade guide in the changelog](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/rust/CHANGELOG.md#upgrading-from-02)
(from 0.1: [here](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/rust/CHANGELOG.md#upgrading-from-01)).

> **Status: 0.3, verify before production.** The drivers and the test fixtures are built from
> each provider's *published documentation* and official SDK/plugin code, not from recorded
> traffic with live merchant accounts. The test suite proves the pipeline and the signature
> strings; Kashier, PaySky and PayTabs publish known-answer vectors, and the Paymob, PayTabs,
> Geidea, OPay, Fawaterak and Fawry signatures are pinned to values computed by running their
> official plugin, SDK or documentation-sample code. **Run every provider you use through its
> sandbox (checkout, webhook, inquiry, refund) before going live.**
> Points not confirmed by the providers' docs, each configurable (details in
> [`docs/PROVIDERS.md`](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/docs/PROVIDERS.md)):
>
> - **Paymob**: the default checkout URL `accept.paymob.com/unifiedcheckout/` comes from the official Postman
>   collection, while the docs page shows `eg.checkout.paymob.com` (`checkout_url`).
> - **Fawry**: taken from archived copies of the developer portal (the live portal did not
>   respond); the cancel-unpaid-order signature order follows the PHP and Python samples, while
>   the docs' table and the JS sample put `orderRefNo` first; the reference-code method is sent
>   as `PAYATFAWRY` (the docs spell it both ways).
> - **Geidea**: the HPP redirect URL is inferred from an example (`checkout_url`); the refund
>   path is v2 in the docs and v1 in the official plugin; HMAC-SHA256 + Base64 follows the
>   samples (the docs say "SHA-256").
> - **OPay**: the refund path (`/payment/refund/create` vs `/transaction/refund`) and the host
>   names differ between pages.
> - **Fawaterak**: the `getInvoiceData` fields other than `paid`, `total`, `currency` and
>   `payment_method` are not documented; settlement only trusts `paid`.
> - **XPay**: no published signature vector; the scheme (`t=…,v1=…`, HMAC-SHA256 of
>   `"{t}.{body}"`) is taken from the docs and XPay's own WooCommerce plugin.
> - **MyFatoorah**: the webhook signature is pinned to MyFatoorah's official PHP library, but
>   MyFatoorah publishes no vector; the answer of the refund-status call for an invoice with no
>   refunds is undocumented (treated as no refund); saved cards are not supported by this driver.
> - **Kashier saved cards**: the token-charge `timestamp` format and the `interactionSource` for
>   merchant-initiated charges (`MOTO` by default; the recurring guide names `CONTAUTH`) are not
>   settled by the docs, and `saveCard` defaults to `forced` (configurable).
> - **Stripe**: pinned to API version `2026-12-16.endive` (`api_version` option); the rounding
>   step for three-decimal currencies (multiples of 10) and minimum amounts for currencies Stripe
>   doesn't list (EGP, SAR) are not settled by the docs.
> - **PayPal**: the certificate hosts allowed for webhook signatures (`api.paypal.com`,
>   `api.sandbox.paypal.com`; `cert_hosts`) are partly confirmed; the shape of the
>   `PAYMENT.CAPTURE.REVERSED` resource is inferred from the event table; whether PayPal re-signs
>   retried deliveries with a new transmission time is not documented.

## Contents

- [Support](#support)
- [Supported gateways](#supported-gateways)
- [Overview](#overview)
- [At a glance](#at-a-glance)
- [Install](#install)
- [Quick start](#quick-start)
- [Configuration](#configuration)
- [Drivers](#drivers)
- [Checkout](#checkout)
- [Stripe and PayPal from Egypt](#stripe-and-paypal-from-egypt)
- [Routing, failover and the payment picker](#routing-failover-and-the-payment-picker)
- [Routing rules and multi-currency](#routing-rules-and-multi-currency)
- [Stored payments](#stored-payments)
- [Webhooks](#webhooks)
- [Return pages and polling](#return-pages-and-polling)
- [Refunds, voids, captures and cancellations](#refunds-voids-captures-and-cancellations)
- [Saved cards](#saved-cards)
- [Payouts](#payouts)
- [Events](#events)
- [Reconciliation and retries](#reconciliation-and-retries)
- [Fees and commission](#fees-and-commission)
- [Scopes: central, tenants and on behalf of a tenant](#scopes-central-tenants-and-on-behalf-of-a-tenant)
- [Settings and credentials from a settings table](#settings-and-credentials-from-a-settings-table)
- [The `money` feature](#the-money-feature)
- [Testing your application](#testing-your-application)
- [Security model](#security-model)
- [PHP/Laravel mapping](#phplaravel-mapping)
- [Cargo features](#cargo-features)
- [License](#license)
- [Trademarks](#trademarks)

## At a glance

| | |
| --- | --- |
| One interface | `Egypay::driver("paymob")`, `egypay::default_driver()`, `extend` for your own gateways |
| Providers | Paymob (Intention API and legacy Accept), Fawry, Kashier, Geidea, PaySky, OPay, Fawaterak, PayTabs Egypt, XPay, MyFatoorah, Stripe, PayPal, and a fake |
| Methods | cards, mobile wallets, Fawry reference codes, kiosks (Aman, Masary through aggregators), ValU and other BNPL, bank installments, Meeza, Apple Pay, Google Pay, Link, PayPal, InstaPay |
| Checkout actions | redirect, iframe, hosted script (lightbox), reference code with expiry, wallet redirect, client secret |
| Routing | primary + ordered fallbacks, failover only when the provider certainly holds nothing, circuit breaker, availability per method, currency and amount |
| Rules | route and constrain rules on country, amount, currency, methods, customer groups, tenant, channel, purpose, metadata and time; central, tenant and locked central layers; from code, the environment, settings or a table; validated, simulated and explained |
| Currencies | base amount on the intent, presentment currency per gateway, exact conversion with one half-up rounding, rate locked 30 minutes per intent, refunds through the locked rate |
| Picker | every gateway × method with label, logo key, surcharge, fees and limits; the customer's choice runs on that gateway |
| Status | one `PaymentStatus` (`pending`, `requires_action`, `authorized`, `paid`, `partially_refunded`, `refunded`, `voided`, `failed`, `expired`, `cancelled`) with monotonic transitions |
| Webhooks | one-line routes or one callback URL for every gateway, provider signatures verified on the raw bytes, fail closed, replay-proof receipts, strict amount checks, exactly-once settlement |
| Scopes | central, tenant, or both; tables in the central database or each tenant's; payments collected for a tenant are mirrored to it |
| Settings | merchant accounts and routing from code, the environment, tenant data or a `spatie/laravel-settings` table (Laravel `Crypt` values decrypted) |
| Storage | `payment_transactions`, intents, history, refunds, webhook receipts, the event outbox, saved cards and payouts, with migrations |
| Operations | `egypay:drivers`, `egypay:reconcile`, `egypay:webhooks:retry`, `egypay:outbox`, `egypay:routing:validate`, `egypay:routing:simulate`, `egypay:routing:export`; opt-in, gated admin routes |
| Testing | `Egypay::fake`, signed webhooks for every provider, provider responses replayed through the framework's HTTP fake |

Docs: [`docs/REQUIREMENTS.md`](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/docs/REQUIREMENTS.md) (what and why),
[`docs/DESIGN.md`](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/docs/DESIGN.md) (how), [`docs/PROVIDERS.md`](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/docs/PROVIDERS.md) (every provider's
endpoints and signatures, with links to the official documentation),
[`docs/ROUTING.md`](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/docs/ROUTING.md) (routing rules, currencies and countries). The rule documents
and conformance vectors in [`spec/`](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/spec) are language-neutral: the PHP and Go ports implement the same specification.

## Install

```toml
[dependencies]
egypay = { version = "0.3", default-features = false, features = ["postgres", "paypal"] }
# or "mysql" / "sqlite"; add "tenancy" for laravel-rust-tenants 0.5 and "money" for
# laravel-rust-moneyable 0.2; "paypal" adds the PayPal driver (on by default)
```

With the `money` feature, depend on laravel-rust-moneyable under its library name:

```toml
money = { package = "laravel-rust-moneyable", version = "0.2" }
```

Register the service provider. It reads the config from the environment, registers the `Egypay`
manager, the migrations, the routes and the commands:

```rust,no_run
# let _ =
laravel::Application::configure()
    .with_providers(|providers| {
        providers.add(egypay::EgypayServiceProvider::new());
    })
# ;
```

Then run `migrate`.

## Quick start

```ini
EGYPAY_DEFAULT=paymob
EGYPAY_MODE=sandbox
EGYPAY_PAYMOB_SECRET_KEY=egy_sk_test_...
EGYPAY_PAYMOB_PUBLIC_KEY=egy_pk_test_...
EGYPAY_PAYMOB_HMAC_SECRET=...
EGYPAY_PAYMOB_INTEGRATION_IDS=card=4512345,wallet=4512346
EGYPAY_RETURN_SUCCESS_URL=https://shop.example/orders/paid
EGYPAY_RETURN_FAILURE_URL=https://shop.example/orders/failed
EGYPAY_RETURN_PENDING_URL=https://shop.example/orders/pending
```

```rust,no_run
use egypay::{CheckoutRequest, Customer, Money, PaymentMethod, Payments};

async fn pay(order_id: i64) -> egypay::Result<serde_json::Value> {
    let payments = Payments::current().await?;
    let started = payments
        .checkout(
            "paymob",
            CheckoutRequest::new(Money::egp(250_00)) // 250.00 EGP, in piasters
                .customer(Customer::new("Mona", "Adel", "mona@example.com", "+201000000000"))
                .method(PaymentMethod::Card)
                .description("Order #1042")
                .metadata("order_id", order_id)
                .idempotency_key(format!("order-{order_id}")),
        )
        .await?;
    // `{reference, status, link, action, ...}` for the frontend.
    Ok(started.to_frontend())
}
```

Listen for the result:

```rust,no_run
use egypay::events::PaymentSucceeded;
use laravel::event::Event;

async fn mark_order_paid(event: Event<PaymentSucceeded>) -> laravel::Result<()> {
    let order_id = event.payment.metadata["order_id"].as_i64();
    // mark the order paid
    Ok(())
}

# let _ =
laravel::Application::configure()
    .with_events(|events, _| {
        events.listen(mark_order_paid);
    })
# ;
```

Point the provider's webhook (callback) URL at `https://your-app/egypay/webhooks/paymob`.
`checkout` already sends that URL and the return URL with every payment.

## Configuration

Every setting has an environment variable; `EgypayConfig` can also be built in code.

| Variable | Meaning | Default |
| --- | --- | --- |
| `EGYPAY_DEFAULT` | default driver | `paymob` |
| `EGYPAY_MODE` | `sandbox` or `live` for every driver | `sandbox` |
| `EGYPAY_<DRIVER>_MODE` | per-driver mode | `EGYPAY_MODE` |
| `EGYPAY_<DRIVER>_<KEY>` | a credential or option the driver declares (see `egypay:drivers`) | — |
| `EGYPAY_DRIVERS` | extra config names, each with `EGYPAY_<NAME>_DRIVER` (two Paymob accounts, a KSA host…) | — |
| `EGYPAY_PREFIX` | URL prefix of the routes | `egypay` |
| `EGYPAY_ROUTES` | register the routes from the service provider | `true` |
| `EGYPAY_STATUS_ROUTE` | expose the polling route | `false` |
| `EGYPAY_WEBHOOK_QUEUE` | process webhooks in a queued job | `false` |
| `EGYPAY_WEBHOOK_QUEUE_NAME` | the queue | `default` |
| `EGYPAY_WEBHOOK_TOLERANCE` | max age (seconds) of a signed callback timestamp, `0` = off | `0` |
| `EGYPAY_RETURN_SUCCESS_URL`, `_FAILURE_URL`, `_PENDING_URL` | where the return route sends the browser | `/` |
| `EGYPAY_HTTP_TIMEOUT` | seconds per provider call | `30` |
| `EGYPAY_RECONCILE_AFTER` | minutes before `egypay:reconcile` inquires an open payment | `15` |
| `EGYPAY_RECONCILE_MAX_AGE_DAYS` | days after which reconcile leaves an open payment alone | `14` |
| `EGYPAY_STORAGE` | `central`: every owner's rows in the central database, scoped by `tenant_id`; `scoped`: each tenant's rows in its own database | `central` |
| `EGYPAY_ROUTE` | gateways tried in order by routed checkouts, primary first | the default driver |
| `EGYPAY_CIRCUIT_THRESHOLD` | consecutive outages that open a gateway's circuit, `0` = off | `5` |
| `EGYPAY_CIRCUIT_COOLDOWN` | seconds an open circuit skips the gateway | `60` |
| `EGYPAY_CALLBACK_GATEWAYS` | gateways the single callback URL tries | every configured one |
| `EGYPAY_<DRIVER>_ENABLED` | take new checkouts (existing payments always settle) | `true` |
| `EGYPAY_<DRIVER>_METHODS`, `_CURRENCIES`, `_MIN_MINOR`, `_MAX_MINOR` | what the gateway is offered for | everything |
| `EGYPAY_<DRIVER>_LABEL`, `_LOGO` | the picker's display name and logo key | the driver's |
| `EGYPAY_<DRIVER>_AMOUNT_POLICY` | `exact`, or `at_least` to accept an overpayment (recorded) | `exact` |
| `EGYPAY_<DRIVER>_LIMITS_CURRENCY` | the currency `_MIN_MINOR`/`_MAX_MINOR` are in | the payment's |
| `EGYPAY_ROUTING_RULES`, `_PATH` | central routing rules (a rule-set JSON document, or a file) | none (0.2 routing) |
| `EGYPAY_ROUTING_RULES_TABLE` | also read rules from `payment_routing_rules` | `false` |
| `EGYPAY_ROUTING_ADMIN_ROUTES` | register the routing admin routes (still refused until a gate is installed) | `false` |
| `EGYPAY_FX_RATES` | static exchange rates, `USD:EGP=48.25,SAR:EGP=13.10` | none |
| `EGYPAY_FX_ROUNDING`, `EGYPAY_FX_MARKUP_BPS`, `EGYPAY_FX_QUOTE_TTL` | rounding, default spread and how long a rate stays locked (seconds) | `half_up`, `0`, `1800` |

Sandbox and live select each provider's documented hosts; `base_url` (and the other URL options)
override them. Secrets are held in `Secret`, which prints as `[redacted]` in `Debug`, `Display` and
serde, and every raw payload is redacted before it is stored or logged.

## Drivers

| Driver | Keys (secrets in bold) | Operations | Webhook proof |
| --- | --- | --- | --- |
| `paymob` | **secret_key**, **hmac_secret**, public_key, integration_ids | checkout (Intention, unified checkout), inquire, refund, void | HMAC-SHA512 over the transaction fields, located by the signed order id |
| `paymob_legacy` | **api_key**, **hmac_secret**, integration_ids, iframe_id | checkout (Accept auth → order → payment key → iframe), inquire, refund, void | same |
| `fawry` | **secure_key**, merchant_code | charge (reference code, card, wallet), status v2, refund, cancel unpaid | SHA-256 `messageSignature` over reference, amounts and status |
| `kashier` | **secret_key**, **api_key**, merchant_id, save_card_mode, token_interaction_source | payment sessions, inquire, refund, void, saved cards (save at checkout, charge the token) | HMAC-SHA256 over the sorted `signatureKeys`, which must include order, amount, currency and status |
| `geidea` | **api_password**, public_key | session + HPP, inquire, refund, void, cancel | HMAC-SHA256 signature; settled by inquiry |
| `paysky` | **secret_key** (hex), merchant_id, terminal_id | lightbox (SecureHash), inquire | signed notification; settled by inquiry |
| `opay` | **secret_key**, public_key, merchant_id | cashier create, status, refund | HMAC-SHA3-512 over the callback fields |
| `fawaterak` | **api_key** | `invoiceInitPay` (redirect, Fawry / Meeza / Aman / Masary codes), inquire | HMAC-SHA256 hash key; settled by inquiry |
| `paytabs` | **server_key**, profile_id | hosted payment page, query, refund, void, capture | HMAC-SHA256 `signature` header over the body |
| `xpay` | **secret_key**, **webhook_secret** | Checkout Sessions (card, Fawry reference, valU, Apple Pay), inquire, refund, void | HMAC-SHA256 `XPay-Signature` over a timestamp and the raw body, 5-minute replay window |
| `myfatoorah` | **api_key**, **webhook_secret**, country (default `EGY`) | payment page (v3 `payments`), invoice inquiry, refund, methods and service charges from `InitiatePayment` for the picker | Base64 HMAC-SHA256 `MyFatoorah-Signature` (webhook version 2) over the event's fields; settled by inquiry |
| `stripe` | **secret_key**, **webhook_secret** (several, comma-separated, while rolling), api_version, account_country, adaptive_pricing | Checkout Sessions (hosted or embedded), inquiry, refund, void, manual capture, saved cards and off-session charges, disputes | `Stripe-Signature` (HMAC-SHA256 of `"{t}.{body}"`, `v1`), 5-minute tolerance both ways, pinned API version; snapshot events only |
| `paypal` | **client_id**, **client_secret**, webhook_id, verify (`local`/`postback`), cert_hosts, vault | Orders v2 (redirect to approval, captured once by egypay), inquiry, refund, vaulted payment methods, disputes and reversals | `PAYPAL-TRANSMISSION-SIG`: RSA-SHA256 over `id|time|webhook_id|crc32(body)`, verified locally with the certificate from an allow-listed PayPal host (or by PayPal's verify API) |
| `fake` | **secret** | everything, scripted | HMAC-SHA256 header |

"Settled by inquiry" means the provider's signature doesn't cover the outcome (status and amount),
so the webhook only triggers an inquiry and the inquiry's answer is applied. Run `egypay:drivers`
to see every configured driver, its mode and what it supports.

ValU, Aman and Masary have no public merchant API: they are reached through Paymob, Fawry, OPay,
Fawaterak, PayTabs and XPay as methods (`PaymentMethod::Bnpl { provider: BnplProvider::Valu }`,
`PaymentMethod::Kiosk { network }`). Easykash and Khazna publish no API documentation and Moyasar
doesn't serve Egypt, so none of them has a driver; see `docs/PROVIDERS.md`.

Use a driver directly when you don't want storage:

```rust,no_run
use egypay::PaymentRef;
# use egypay::{CheckoutRequest, Money};
# async fn example() -> egypay::Result<()> {

let paymob = egypay::driver("paymob").await?;
let request = CheckoutRequest::new(Money::egp(100_00));
let checkout = paymob.checkout(&request).await?;
let payment = PaymentRef::new(checkout.reference.clone(), request.amount.clone());
let inquiry = paymob.inquire(&payment).await?;
# Ok(())
# }
```

Add your own gateway by implementing `egypay::Gateway` and registering it:

```rust,no_run
# async fn example() -> laravel::Result<()> {
# #[allow(non_snake_case)]
# let MyGateway = egypay::drivers::fake::FakeGateway::new();
let egypay = laravel::resolve::<egypay::Egypay>().await?;
egypay.extend(MyGateway);
# Ok(())
# }
```

## Checkout

`CheckoutRequest` carries the amount (integer minor units, `Money::egp(150_50)` is 150.50 EGP),
customer, items, methods, metadata, provider options, an idempotency key and optional URLs. The
result is a `Checkout` whose `action` tells the frontend what to do:

| `CheckoutAction` | Frontend |
| --- | --- |
| `Redirect { url }` | send the browser there (hosted page, wallet authorisation) |
| `Iframe { url }` | embed it |
| `HostedSession { session_id, url, script_url, public_key }` | open `url`, or mount the provider's JS SDK |
| `Lightbox { script_url, params }` | PaySky's lightbox |
| `ReferenceCode { code, network, expires_at, qr_code }` | show the Fawry / Aman / Masary code |
| `AwaitApproval { channel, qr_code }` | tell the customer to approve on their phone |

`to_frontend()` gives the same as JSON with a `link` shortcut.

## Stripe and PayPal from Egypt

The Stripe and PayPal drivers are generic: they work with whatever merchant account you have,
in any country those providers serve, and nothing in them assumes a country. Know the limits
before choosing them for an Egyptian business:

- **Stripe doesn't onboard businesses based in Egypt.** Using it needs a legal entity and bank
  account in a country Stripe supports (a US LLC, a UK or UAE company…). Egyptian customers' cards
  can still pay a Stripe account abroad, in the currencies that account supports.
- **PayPal can't charge in EGP**, and a PayPal account registered in Egypt can't use the
  advanced card fields or save payment methods (vaulting). PayPal is offered here for
  international customers paying in a supported currency (USD, EUR, GBP, …).
- Both convert: egypay charges a converted presentment amount through the locked rate of the
  payment (see [Routing rules and multi-currency](#routing-rules-and-multi-currency)) and records
  what was settled and what the customer paid in their own currency, but the money you receive
  depends on the provider's own conversion and fees.

Stripe settles from the signed webhook when the event carries the outcome (`checkout.session.completed`
with `payment_status=paid`, `payment_intent.succeeded`), and reads the card's country, the saved
card and the settled amount by one inquiry. PayPal orders need the merchant to capture them after
the payer approves: egypay does that once (a conditional claim, outside any transaction, with a
deterministic `PayPal-Request-Id`) from whichever path sees the approval first: the return page,
the `CHECKOUT.ORDER.APPROVED` webhook or `egypay:reconcile`. PayPal's webhook signature needs a
certificate download, so PayPal webhooks are verified by the asynchronous path; a certificate
URL outside `cert_hosts` is refused without being fetched, and a failed download answers 503 so
PayPal retries. Stripe disputes and PayPal disputes and reversals dispatch `PaymentDisputed` once
per provider event; the payment's status doesn't change, and it is flagged `needs_review`.

## Routing, failover and the payment picker

`payments.checkout("paymob", request)` runs on the gateway you name. To let egypay choose, give
it a route (or set `EGYPAY_ROUTE=paymob,kashier,fawry`, or the owner's `route` setting):

```rust,no_run
use egypay::{CheckoutRequest, Money, Payments, Route};

# async fn example() -> egypay::Result<()> {
let payments = Payments::current().await?;
let started = payments
    .checkout_routed(
        CheckoutRequest::new(Money::egp(400_00)).idempotency_key("order-1042"),
        Some(Route::primary("paymob").then("kashier")),
    )
    .await?;
// started.payment.provider is the gateway that took it.
# Ok(())
# }
```

A gateway is **skipped** when it is disabled, not configured, doesn't offer the method, currency
or amount, or its circuit is open (`EGYPAY_CIRCUIT_THRESHOLD` outages in a row). After a failed
call, routing **moves on only when the provider certainly holds nothing**: the connection was
refused or never established, or the provider refused the request outright (a 4xx validation
error). A timeout, a 5xx, a dropped connection or an unreadable answer may mean the provider
created the payment, so routing **stops**: the attempt stays `pending` for reconciliation, the
error is returned, and a retry with the same idempotency key is refused until the open attempt
settles. No customer is charged twice by failover.

Each attempt is a row of its own, settled only by the gateway that created it; all of a checkout's
attempts belong to one **payment intent** (`payments.intent(reference)`,
`payments.attempts(reference)`). If two attempts of one intent are both paid (a customer who paid
twice), the second is flagged `needs_review` and `PaymentNeedsReview` is dispatched.

### The picker (two-step checkout)

```rust,no_run
use egypay::{CheckoutRequest, Money, PaymentMethod, Payments, Selection};

# async fn example() -> egypay::Result<()> {
let payments = Payments::current().await?;
// 1. Create the intent and list the options for your payment page.
let intent = payments
    .create_intent(CheckoutRequest::new(Money::egp(400_00)).idempotency_key("order-1042"))
    .await?;
for option in payments.options(&intent.reference).await? {
    // option.gateway, option.method, option.label, option.logo (a logo key, e.g. "paymob"),
    // option.total (amount + surcharge), option.surcharge, option.fees, option.min,
    // option.max, option.available, option.reason; for gateways that list their methods
    // (MyFatoorah), option.provider_label and option.provider_charge (what the gateway adds)
}
// 2. Run the customer's choice. The same choice again returns the open attempt.
let started = payments
    .execute(
        &intent.reference,
        Selection::new("fawry").method(PaymentMethod::FawryReference),
    )
    .await?;
# Ok(())
# }
```

Surcharges and fee estimates come from the manager's `FeeSchedule`
(`egypay.set_fees(FeeSchedule::new().surcharge(FeeRule::fixed(500).provider("fawry")))`). `execute`
never fails over: the customer chose that gateway.

A gateway can list its own methods for an amount (`Gateway::provider_methods`). MyFatoorah does,
from `InitiatePayment`: the picker then offers the methods enabled on the account, with the
gateway's own service charge in `provider_charge` when the customer pays it. MyFatoorah adds that
charge on its own page, and its docs don't say whether the paid invoice then reports the amount
with or without it. If customers pay the charge, set `EGYPAY_MYFATOORAH_AMOUNT_POLICY=at_least`:
with the default `exact` policy a larger reported amount doesn't settle the payment (it stays
open and an amount-mismatch event is recorded).

## Routing rules and multi-currency

Rules choose the gateways, in order, and the currency each charges in, from the customer's
country, the amount, groups, channel, purpose, tenant, metadata or time. They come from code,
`EGYPAY_ROUTING_RULES`, the `routing_rules` setting, or the `payment_routing_rules` table; a
central rule can be **locked** so tenants can't override it (layering: locked central rules, then
the tenant's rules, then the other central rules).

```json
{
  "version": "1",
  "rules": [
    { "id": "egypt", "kind": "route",
      "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
      "then": { "gateways": [ { "gateway": "paymob" }, { "gateway": "kashier" } ] } },
    { "id": "world", "kind": "route",
      "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
      "then": { "gateways": [ { "gateway": "stripe", "currency": "USD" },
                              { "gateway": "paypal", "currency": "USD" } ],
                "country_sensitive": true } }
  ],
  "default": { "use": "settings_route" }
}
```

- **No rules, no change**: without rules, routing is exactly 0.2's.
- **An unknown attribute matches nothing** except `missing`: a customer with no country matches
  neither `eq EG` nor `ne EG`, and falls to the default route unless a rule says otherwise.
- **Currencies**: the intent keeps the base amount; each attempt may be charged in a presentment
  currency, converted exactly with one half-up rounding to the gateway's step, through a rate
  **locked for 30 minutes per intent** (`EGYPAY_FX_QUOTE_TTL`), with an optional per-rule spread
  (`markup_bps`). An amount that converts to zero is refused. The webhook's amount is checked
  against the attempt's presentment amount; refunds go through the same locked rate.
- **Country** comes from the explicit country, billing address, phone number or the IP (an edge
  header only from an edge you declare). None of them is proof: a `country_sensitive` rule flags
  the payment for review when the card's country doesn't match.
- **Why this gateway**: each intent stores its decision (the matched rules, the candidates and
  their currencies and rates, the dropped gateways with a reason, the resolved country and a
  condition-by-condition trace): `payments.decision(reference)`.
- **Tools**: `egypay:routing:validate`, `egypay:routing:simulate --amount 1500.00 --currency EGP
  --country SA`, `egypay:routing:export`, and opt-in admin routes (`EGYPAY_ROUTING_ADMIN_ROUTES`)
  that refuse every request until you install a gate with `set_routing_admin_gate`.

The full reference, with every attribute, operator and validation code, is
[`docs/ROUTING.md`](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/docs/ROUTING.md).

## Stored payments

`Payments` stores every checkout in `payment_transactions` and keeps it in sync:

- **Idempotency**: the same `idempotency_key` with the same amount, currency and methods returns
  the stored checkout (`replayed: true`) without calling the provider; a different request with the
  key is `Error::IdempotencyConflict`; a failed attempt can be retried with the same key.
- **History**: every transition is a row in `payment_transaction_events` (`payments.history(ref)`).
- **Raw data**: the request, response and last payload are stored redacted.

```rust,no_run
# use egypay::{PaymentStatus, Payments};
# async fn example(reference: String) -> egypay::Result<()> {
let payments = Payments::current().await?;
let payment = payments.find_or_fail(&reference).await?;
let payment = payments.sync(&reference).await?; // inquire now and apply
payments.mark(&reference, PaymentStatus::Paid, "paid at the branch").await?; // manual
# Ok(())
# }
```

## Webhooks

The service provider registers the routes (`EGYPAY_ROUTES=false` to do it yourself with
`egypay::routes(router)`):

| Route | Purpose |
| --- | --- |
| `ANY /egypay/webhooks/{driver}/{tenant?}` | provider callbacks |
| `ANY /egypay/callback/{tenant?}` | one URL for every gateway: each candidate verifies the raw request; exactly one must succeed |
| `GET\|POST /egypay/return/{driver}/{tenant?}` | the customer's browser after paying |
| `GET /egypay/transactions/{reference}/{tenant?}` | status polling (opt in) |

They live outside the `web` group, so no CSRF or session applies. A webhook goes through:

1. **Verify** with the driver's own scheme on the raw body and query, before anything is looked
   up. Unknown driver → 404; missing credentials, missing signature, wrong signature or a stale
   signed timestamp → 401. Nothing is stored or queued for a rejected webhook; it is logged and
   `WebhookRejected` is dispatched. On the single callback URL the provider is identified by whose
   signature verifies, never by the payload; none or more than one is a 401.
2. **Receipt**: the verified event is stored under a unique `(provider, tenant, event key)`.
   A repeat of a processed event is acknowledged without being processed again.
3. **Locate** the payment by the signed fields only, inside the tenant and provider.
4. **Confirm**: drivers whose signature doesn't cover the outcome, and refund or void events, are
   confirmed by an inquiry.
5. **Apply** in a transaction under a row lock (provider calls never run inside it): the amount
   and currency must equal the stored ones before anything is marked paid or authorised (or be at
   least the stored amount with the `at_least` policy, recorded); a report without an amount
   settles nothing; transitions never go backwards, so a late "pending" after "paid" changes
   nothing; refund totals never exceed the payment. A payment on a gateway that was disabled
   since still settles.
6. **Answer** with the driver's acknowledgement (PaySky's JSON body, a plain 200 elsewhere). A
   failure answers 500 so the provider retries, and the receipt is kept for `egypay:webhooks:retry`.

With `EGYPAY_WEBHOOK_QUEUE=true`, steps 3–5 run in the `egypay.process_webhook` job (5 tries,
backoff 10 s, 1 min, 5 min, 30 min).

## Return pages and polling

The return route never settles anything: it verifies what the provider signed, runs an inquiry,
applies its result, then redirects (303) to the success, failure or pending page with
`?reference=…&status=…`. An unverifiable return goes to the pending page with `status=unverified`.

With `EGYPAY_STATUS_ROUTE=true`, `GET /egypay/transactions/{reference}` returns
`{reference, status, amount, amount_minor, refunded_minor, currency, link, action, paid_at}` with
`Cache-Control: no-store`, for a page that polls until the webhook lands.

## Refunds, voids, captures and cancellations

```rust,no_run
use egypay::RefundRequest;
# use egypay::{Money, Payments};
# async fn example(payments: Payments, reference: String) -> egypay::Result<()> {

// Partial refund; the refund reference makes it idempotent.
let refund = payments
    .refund(&reference, RefundRequest::new(Money::egp(50_00)).refund_reference("rma-77"))
    .await?;

payments.void(&reference).await?;            // authorised or same-day paid → voided
payments.capture(&reference, None).await?;   // authorised → paid (PayTabs; None = the full amount)
payments.cancel(&reference).await?;          // pending → cancelled (expires Fawry codes)
# Ok(())
# }
```

A refund reserves its amount under the payment's row lock before the provider is called, so two
concurrent refunds can't exceed what was paid (`Error::RefundExceedsPaid`). A clear refusal
releases the reservation. A timeout, an unreadable answer or a provider 5xx keeps it `pending`,
because the provider may have refunded; settle it with `payments.complete_refund(reference,
status, provider_id)` once you know. Drivers that can't refund return `Error::Unsupported`.

## Saved cards

Ask a checkout to save the card; the token is kept only when it arrives in a verified webhook or
inquiry of a successful payment, for a customer with an id, encrypted with the application key:

```rust,no_run
use egypay::{CheckoutRequest, Customer, Money, Payments};

# async fn example() -> egypay::Result<()> {
let payments = Payments::current().await?;
let customer = || Customer::new("Mona", "Adel", "mona@example.com", "+201000000000").id("42");
payments
    .checkout("fake", CheckoutRequest::new(Money::egp(10_00)).customer(customer()).save_card())
    .await?;
// later
let cards = payments.saved_cards("42").await?; // brand, last four, expiry; never the token
let started = payments
    .charge_saved_card(cards[0].id, CheckoutRequest::new(Money::egp(75_00)).customer(customer()))
    .await?;
# Ok(())
# }
```

A card is charged on the gateway that saved it, for the customer it belongs to only. Which drivers
can charge a saved card is listed in [`docs/PROVIDERS.md`](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/docs/PROVIDERS.md); the others return
`Error::Unsupported`.

Kashier: the checkout asks the payment session to save the card under the customer's id
(`saveCard`, `forced` by default; `EGYPAY_KASHIER_SAVE_CARD_MODE=optional` lets the customer
choose). Kashier's webhook carries the token outside its signature, so egypay never takes it from
there: once the payment is paid, the inquiry reads the token from Kashier's transaction record and
keeps it only if it is in that customer's saved-card list (both server-to-server calls). A saved
card is charged with Kashier's pay-with-token API (`interactionSource` `MOTO` by default,
`EGYPAY_KASHIER_TOKEN_INTERACTION_SOURCE` to change it; `options["enable_3ds"] = true` asks for
3-D Secure, which returns a redirect). A charge whose answer is lost stays pending and is resolved
by the inquiry, never sent twice.

Stripe: `save_card()` with a customer id sets `setup_future_usage=off_session` and creates (or
reuses) a Stripe customer; the payment method is read from the paid PaymentIntent by inquiry and
saved with its Stripe customer. `charge_saved_card` creates a confirmed off-session PaymentIntent
(`Idempotency-Key` from the reference); one that needs the customer's authentication returns
`AwaitApproval`, and a later `payment_intent.payment_failed` fails it.

PayPal: with `EGYPAY_PAYPAL_VAULT=true` the order asks PayPal to vault the payer's PayPal wallet
(`store_in_vault: ON_SUCCESS`), and the vault id from the captured order is saved. PayPal accounts
registered in Egypt can't vault.

## Payouts

`payments.payouts().send(provider, PayoutRequest::new(amount, method, destination, key))` sends
money through a `PayoutGateway` you register with `egypay.extend_payouts(...)`. The idempotency
key returns the first payout; the destination is stored encrypted; a timeout or 5xx leaves the
payout `pending` and is never re-sent, and `payouts().sync(reference)` asks the provider. egypay
ships the interface and `FakePayouts`; no Egyptian gateway publishes a disbursement API that could
be implemented and verified from public documentation, so there is no real payout driver yet.

## Events

Written to an outbox in the same transaction as the change, then dispatched through the
framework's event bus after the commit, in the scope of the payment's owner. A listener that fails
leaves the event in the outbox; `egypay:outbox` (schedule it) delivers it again, so delivery is at
least once and each change is written exactly once. Make listeners idempotent (the payment
reference is a good key). Called inside your own database transaction, egypay delivers the events
after your transaction commits, and never when it rolls back.

| Event | When |
| --- | --- |
| `PaymentSucceeded` | a payment became paid |
| `PaymentAuthorized` | a payment was authorised (capture later) |
| `PaymentFailed`, `PaymentExpired`, `PaymentCancelled`, `PaymentVoided` | the matching transition |
| `PaymentRefunded { payment, amount, refund }` | a refund succeeded |
| `PaymentStatusChanged { payment, from, to, source }` | any transition |
| `AmountMismatch { payment, expected, received, reported_status, source }` | a provider reported a different (or no) amount; nothing settled |
| `PaymentNeedsReview { payment, reason }` | paid after it failed, expired or was cancelled, a second paid attempt of one intent, or a card country that contradicts a `country_sensitive` route |
| `PaymentDisputed { payment, dispute, amount }` | a Stripe dispute, a PayPal dispute or reversal (once per provider event; the status is unchanged) |
| `WebhookReceived { provider, tenant_id, event, duplicate }` | a verified webhook |
| `WebhookRejected { provider, tenant_id, reason, status }` | a refused webhook |

## Reconciliation and retries

Schedule these:

```text
egypay:reconcile [--older-than MIN] [--limit 500] [--tenant ID ...|--all-tenants]
egypay:webhooks:retry [--older-than 1] [--limit 500] [--max-attempts 20] [--tenant ID ...|--all-tenants]
egypay:outbox [--tenant ID ...|--all-tenants|--central]
egypay:drivers
```

`egypay:reconcile` inquires open payments not checked for `--older-than` minutes, least recently
checked first, and stops after `EGYPAY_RECONCILE_MAX_AGE_DAYS`; every driver with an inquiry is
reconciled, including attempts left pending by a timeout. `egypay:webhooks:retry` reprocesses
failed receipts (and ones whose processing was interrupted). `--central` runs a command for the
central application only.

## Fees and commission

```rust,no_run
use egypay::fees::{FeeRule, FeeSchedule};
# use egypay::Money;

let schedule = FeeSchedule::new()
    .gateway(FeeRule::percent_bps(275).plus_fixed(300).provider("paymob").method("card"))
    .gateway(FeeRule::percent_bps(200).provider("paymob").method("wallet"))
    .commission(FeeRule::percent_bps(500).min(1_000));

let quote = schedule.quote("paymob", &Money::egp(1_000_00), Some("card"), false);
// quote.gross, quote.gateway_cost, quote.commission, quote.net
```

Rules are percentages in basis points and/or fixed minor amounts, clamped to a minimum and
maximum, filtered by provider, currency and method; the most specific rule wins. `summarize` totals
a list of payments per currency for settlement reports.

## Scopes: central, tenants and on behalf of a tenant

Every API runs for an owner: the central application or one tenant. `Payments::current()` takes
the current one (the tenant whose scope you are in, else central); `.scope(...)` picks another:

```rust,no_run
use egypay::{CheckoutRequest, Money, Payments, Scope};

# async fn example() -> egypay::Result<()> {
let payments = Payments::current().await?;
let central = payments.scope(Scope::Central);       // the platform's own payments
let acme = payments.scope(Scope::tenant(42));        // tenant 42's payments
let page = acme.find("pay_…").await?;                // only tenant 42's rows are reachable
# Ok(())
# }
```

With the `tenancy` feature (on `laravel-rust-tenants` 0.5), every row carries its owner's
`tenant_id` (`""` for central) and every lookup is scoped to it. Each tenant keeps its own merchant
accounts and routing; a tenant without settings for a driver never uses the central account,
unless you opt in with `TenantCredentials::new().fallback_to_central(true)` (or
`SettingsCredentials::inherit_central(true)`). The webhook and return URLs carry the tenant
(`/egypay/webhooks/kashier/42`), and the handler runs in that tenant: its secret verifies the
signature and only its payments can be reached.

### Collecting on a tenant's behalf

A platform that sells through its own merchant account for a tenant checks out centrally:

```rust,no_run
# use egypay::{CheckoutRequest, Money, Payments, Scope};
# async fn example() -> egypay::Result<()> {
let central = Payments::current().await?.scope(Scope::Central);
let started = central
    .checkout("paymob", CheckoutRequest::new(Money::egp(400_00)).on_behalf_of("42"))
    .await?;
# Ok(())
# }
```

The payment belongs to the central application (its gateway, webhooks and refunds) and is
**mirrored** into tenant 42's payments from checkout on, read-only, with the same reference. Each
change is synced to the mirror through the outbox, in the tenant's own scope (a separate write,
never a cross-database transaction), and retried until it lands; the tenant's listeners receive
the events in the tenant's scope. Only the central application can collect on behalf of a tenant,
and only for a tenant that exists.

### Where the tables live

`EGYPAY_STORAGE=central` (the default) keeps every owner's rows in the central database; the
service provider adds the migrations to the application's. `EGYPAY_STORAGE=scoped` keeps each
tenant's rows in the tenant's own database (one database per tenant): add the migrations to the
tenant migrations as well:

```rust,no_run
# let _ =
laravel::Application::configure().with_providers(|providers| {
    providers.add(egypay::EgypayServiceProvider::new());
    providers.add(tenancy::TenancyServiceProvider::new().bootstrappers(|builder| {
        builder
            .default_bootstrappers()
            .tenant_migrations(egypay::migrations::tenant())
    }));
})
# ;
```

Central payments, and the central side of on-behalf-of payments, stay in the central database
either way.

## Settings and credentials from a settings table

Merchant accounts come from a `CredentialsResolver`: the environment (`EGYPAY_<DRIVER>_<KEY>`), the
tenant's data (`TenantCredentials`, the default with `tenancy`), a closure
(`egypay::credentials::from_fn`), or a `spatie/laravel-settings` table that a Laravel admin panel
already writes:

```rust,no_run
use egypay::overrides::DatabaseSettings;
use egypay::settings_credentials::{CredentialMap, SettingsCredentials};

# async fn example() -> laravel::Result<()> {
let credentials = SettingsCredentials::new(DatabaseSettings::new())
    .map(
        "kashier",
        CredentialMap::new("payment_gateway_kashier") // the settings group
            .field("merchant_id", "merchant_id")       // driver key ← property
            .encrypted("secret_key", "secret_key")     // stored with Crypt::encrypt
            .maybe_encrypted("api_key", "api_key")     // plaintext or Crypt
            .mode_field("environment")                 // "live"/"production" or "sandbox"/"test"
            .enabled_field("is_active"),
    );
laravel::resolve::<egypay::Egypay>().await?.resolve_credentials_with(credentials);
# Ok(())
# }
```

`DatabaseSettings` reads the `settings` table (`group`, `name`, `locked`, `payload`) of the central
database for the central application, and of the tenant's database (or, with one shared database,
the group `tenant:{id}:{group}`) for a tenant. Encrypted values are decrypted with the Laravel
`Crypt` format (AES-256-CBC or AES-*-GCM with `APP_KEY`, base64 JSON with `iv`, `value`, `mac`,
`tag`; PHP-serialized or plain strings), tested against values produced by PHP; a value that
doesn't decrypt is a configuration error, never used as a key. `.crypt(LaravelCrypt::new(key)?)`
decrypts with another application's key.

egypay's own settings (the `egypay` group: `default`, `route`, `mode`, and per-gateway `gateways`
availability, limits, labels and logos) layer over the environment the same way, per owner, when
you register a provider: `EgypayServiceProvider::new().settings(DatabaseSettings::new())`. A
`locked` central value applies to every tenant.

## The `money` feature

Converts between `egypay::Money` and [`laravel-rust-moneyable`](https://crates.io/crates/laravel-rust-moneyable)'s `Money` (`TryFrom` both ways, checking
the currency's minor units):

```rust,no_run
# use laravel_money as money;
# use egypay::CheckoutRequest;
# struct Order { total: money::Money }
# fn example(order: Order) -> egypay::Result<()> {
let price: money::Money = order.total;
let request = CheckoutRequest::new(egypay::Money::try_from(price)?);
# Ok(())
# }
```

With `money`, `egypay::fx::MoneyRates` adapts any laravel-rust-moneyable rate provider into the
exchange rates routing uses: `egypay.set_rates(Rates::new(MoneyRates::new(provider)))`.

## Testing your application

```rust,no_run
use egypay::drivers::fake::FakeGateway;
# use egypay::{Money, PaymentStatus};
# async fn example(reference: String) -> laravel::Result<()> {

let fake = laravel::resolve::<egypay::Egypay>().await?.fake("paymob");
// … run the code that starts a checkout …
fake.assert_checkout_count(1);
fake.set_status(&reference, PaymentStatus::Paid);   // what inquiries answer
fake.fail_next(egypay::Error::timed_out("paymob"));

// A webhook the fake accepts, through your app's route:
let request = FakeGateway::paid_webhook(&reference, &Money::egp(250_00));
# Ok(())
# }
```

For a real driver, `egypay::testing::fake_provider("fawry")` answers every Fawry call with the
fixtures in `fixtures/fawry` (and refuses stray requests), and
`egypay::testing::signed_webhook(&config, &payload)` signs a payload the way the provider does. The
fixtures follow each provider's published documentation.

PayPal signs with a private key no test has: `testing::paypal_delivery(name)` gives deliveries
signed once for the bundled test certificate (install `testing::paypal_test_keys()` with
`set_key_store`, and set `EGYPAY_PAYPAL_WEBHOOK_TOLERANCE=0`, since their time is fixed), and
`testing::sign_paypal_webhook` signs your own deliveries with your own test key and certificate.

## Security model

- **Fail closed**: no credentials, no signature or a wrong signature is a 401; nothing is stored or
  queued, and the rejection is logged.
- **Verify before lookup**: signatures are checked on the raw bytes, in constant time, before any
  payment is read; signed timestamps are held to `EGYPAY_WEBHOOK_TOLERANCE` (XPay: 5 minutes).
- **A signature is not proof of payment** when it doesn't cover the outcome: those drivers settle
  by inquiry.
- **Only signed fields locate a payment** (or the inquiry's answer), only inside the URL's owner,
  and only for the gateway that created it.
- **Amounts always match** before a payment is marked paid or authorised; an `at_least` policy is
  opt-in per gateway and records the overpayment.
- **Exactly once**: each provider event has a unique key; a duplicate, a parallel copy or an
  out-of-order report changes nothing (row locks, conditional updates and a forward-only state
  machine; tested with parallel webhooks on SQLite, MySQL and PostgreSQL). Rows are always locked
  in one order (a payment, then its intent), so concurrent settlements and captures never deadlock;
  a transaction the database cancels anyway runs again from the start.
- **No provider call inside a database transaction**, and no failover after the provider may have
  accepted a payment.
- **Unguessable references** (`pay_` + 128 random bits).
- **Return URLs never settle.**
- **Secrets never logged**: `Secret` redacts itself, payloads are redacted before storage, saved
  card tokens and payout destinations are encrypted.

## PHP/Laravel mapping

| Laravel / PHP | egypay |
| --- | --- |
| `Omnipay::create('Paymob')`, Laravel Manager drivers | `Egypay::driver("paymob")`, `egypay::default_driver()`, `extend` |
| `config/services.php` keys | `EGYPAY_<DRIVER>_<KEY>` |
| Cashier's webhook controller + `VerifyWebhookSignature` | the webhook route, fail-closed verification per driver |
| Cashier's `WebhookReceived` / `WebhookHandled` | `WebhookReceived`, `PaymentSucceeded`, `PaymentStatusChanged` |
| `spatie/laravel-webhook-client` stored calls + retry | `payment_webhook_receipts`, `egypay:webhooks:retry` |
| `Http::fake()` with recorded responses | `egypay::testing::fake_provider` |
| `Payment::fake()` style fakes | `Egypay::fake` / `FakeGateway` |
| stancl/tenancy per-tenant settings | the `tenancy` feature, `TenantCredentials`, `Scope` |
| `spatie/laravel-settings` + `Crypt::encrypt` | `SettingsCredentials`, `DatabaseSettings`, `LaravelCrypt` |
| `brick/money` | `egypay::Money`, `money` feature for `laravel-rust-moneyable` |

## Cargo features

| Feature | Default | What |
| --- | --- | --- |
| `postgres` | yes | PostgreSQL |
| `mysql` | | MySQL |
| `sqlite` | | SQLite |
| `paypal` | yes | the PayPal driver (RSA webhook signatures via `ring` and `x509-cert`) |
| `tenancy` | | `laravel-rust-tenants` 0.5 integration |
| `money` | | conversions and exchange rates with `laravel-rust-moneyable` 0.2 |

## License

MIT

## Trademarks

The logos and names of Paymob, Fawry, Kashier, Geidea, PaySky, OPay, Fawaterak, PayTabs, XPay, MyFatoorah, Stripe, PayPal, Meeza, valU,
Aman, Masary, InstaPay, Apple Pay, Vodafone Cash and the other services named here are trademarks of
their respective owners. They are shown only to identify the services egypay works with. egypay is
not affiliated with, endorsed by or sponsored by any of them.
