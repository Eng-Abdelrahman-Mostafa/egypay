<p align="center">
  <img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/cover.png" alt="egypay cover" width="640">
</p>

# egypay

Egyptian (and international) payment gateways for Laravel-style applications: one interface for
Paymob, Fawry, Kashier, Geidea, PaySky, OPay, Fawaterak, PayTabs, XPay, MyFatoorah, Stripe and PayPal,
webhooks that fail closed and settle exactly once, refunds, routing and failover, multi-currency, saved
cards and multi-tenant scopes.

egypay is one specification with an implementation per language. Every implementation passes the same
[conformance vectors](spec/vectors/egypay) and uses the same [database schema](spec/schema.yaml), so a
Rust service and a Laravel app can share one database.

[![Rust](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/rust.yml/badge.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/rust.yml)
[![PHP](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/php.yml/badge.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/php.yml)
[![Go](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/go.yml/badge.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/go.yml)
[![Node](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/node.yml/badge.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/node.yml)
[![Java](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/java.yml/badge.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/java.yml)
[![.NET](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/dotnet.yml/badge.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/dotnet.yml)
[![Python](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/python.yml/badge.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/python.yml)
[![Spec](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/spec.yml/badge.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/spec.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

## Languages

| Language | Framework | Install | Status |
|---|---|---|---|
| [Rust](rust/) | [laravel-rust](https://crates.io/crates/laravel-rust) 0.4 | `cargo add egypay` | ✓ [crates.io](https://crates.io/crates/egypay) · [docs.rs](https://docs.rs/egypay) |
| [PHP](php/) | Laravel 12 / 13, PHP 8.3+ | `composer require eng-abdelrahman-mostafa/egypay` | ✓ |
| [Go](go/) | [Laravel Go](https://go.laravel.com) 0.4, Go 1.27 | `go get github.com/eng-abdelrahman-mostafa/egypay/go` | ✓ [pkg.go.dev](https://pkg.go.dev/github.com/eng-abdelrahman-mostafa/egypay/go) |
| [Node.js](node/) | framework-free, plus [AdonisJS 7](node/packages/egypay-adonis) and [NestJS](node/packages/egypay-nestjs) adapters; Node.js 22+ | `npm install @eng-abdelrahman-mostafa/egypay` | ✓ [npm](https://www.npmjs.com/package/@eng-abdelrahman-mostafa/egypay) |
| [Java](java/) | framework-free, plus a [Spring Boot 4](java/egypay-spring-boot-starter) starter; Java 21+ | Maven `io.github.eng-abdelrahman-mostafa:egypay-core` (or `egypay-spring-boot-starter`) | ✓ (not yet on Maven Central) |
| [.NET](dotnet/) | framework-free, plus an [ASP.NET Core](dotnet/src/Egypay.AspNetCore) integration; .NET 10+ (SQLite, MySQL, PostgreSQL; SQL Server not supported yet) | `dotnet add package Egypay.AspNetCore` | ✓ (not yet on NuGet) |
| [Python](python/) | framework-free, plus [Django](python/packages/egypay-django) (5.2 LTS, 6.1) and [FastAPI](python/packages/egypay-fastapi) integrations; Python 3.11+ | `pip install egypay` (or `egypay-django`, `egypay-fastapi`) | ✓ (not yet on PyPI) |

How far each one is: [spec/parity/PARITY.md](spec/parity/PARITY.md).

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
[Stripe and PayPal from Egypt](rust/README.md#stripe-and-paypal-from-egypt)):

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
Orange Cash, e& money and WE Pay; see [Drivers](rust/README.md#drivers) for which gateway offers which method.

## Repository

| Path | What |
|---|---|
| [`spec/`](spec/) | The language-neutral specification: requirements, behaviour, the shared database schema, conformance vectors and scenarios, JSON Schemas, provider fixtures, and the parity tool. |
| [`rust/`](rust/) | The `egypay` crate. |
| [`php/`](php/) | The Laravel package, published read-only to [`egypay-php`](https://github.com/Eng-Abdelrahman-Mostafa/egypay-php) for Packagist. |
| [`go/`](go/) | The Go module `github.com/eng-abdelrahman-mostafa/egypay/go`. |
| [`node/`](node/) | The npm packages `@eng-abdelrahman-mostafa/egypay`, `-adonis` and `-nestjs`. |
| [`java/`](java/) | The Maven artifacts `io.github.eng-abdelrahman-mostafa:egypay-core` and `egypay-spring-boot-starter`. |
| [`dotnet/`](dotnet/) | The NuGet packages `Egypay` and `Egypay.AspNetCore`. |
| [`python/`](python/) | The PyPI packages `egypay`, `egypay-django` and `egypay-fastapi`. |
| [`docs/`](docs/) | Requirements, design, provider notes and the routing reference. |
| [`assets/`](assets/) | Logos and artwork. |

Issues and pull requests for every language go to this repository. How a change lands (spec first,
then each language) and how versions and tags work: [CONTRIBUTING.md](CONTRIBUTING.md).

## License

MIT

## Trademarks

The logos and names of Paymob, Fawry, Kashier, Geidea, PaySky, OPay, Fawaterak, PayTabs, XPay, MyFatoorah, Stripe, PayPal, Meeza, valU,
Aman, Masary, InstaPay, Apple Pay, Vodafone Cash and the other services named here are trademarks of
their respective owners. They are shown only to identify the services egypay works with. egypay is
not affiliated with, endorsed by or sponsored by any of them.
