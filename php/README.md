<p align="center">
  <img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/cover.png" alt="egypay cover" width="640">
</p>

# egypay for Laravel

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/LICENSE)

The PHP implementation of [egypay](https://github.com/Eng-Abdelrahman-Mostafa/egypay): Egyptian and
international payment gateways for Laravel 12 and 13 (PHP 8.3+), built on Laravel's HTTP client with no
provider SDKs.

> **Status: in progress.** This package reserves the name and the namespace; it doesn't process payments
> yet. Progress per feature: [PARITY.md](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/spec/parity/PARITY.md).
> Until it is complete, the [Rust implementation](https://crates.io/crates/egypay) is the reference.

```sh
composer require eng-abdelrahman-mostafa/egypay
```

It implements the same [specification](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/spec)
as the Rust and Go packages and creates the same [database tables](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/spec/schema.yaml),
so a Laravel app and a Rust or Go service can share one database.

## Support

egypay is free and MIT-licensed. If it saves you time, you can support its development:
[one-time contribution](https://mostafawave675.gumroad.com/l/hodmrb) (pay what you want) or
[monthly sponsorship](https://mostafawave675.gumroad.com/l/avbnlr).

## Contributing

This repository is a read-only split of the `php/` directory of
[Eng-Abdelrahman-Mostafa/egypay](https://github.com/Eng-Abdelrahman-Mostafa/egypay). Please open issues and
pull requests there.

## License

MIT
