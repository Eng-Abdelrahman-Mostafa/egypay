# egypay for Go

[![Go Reference](https://pkg.go.dev/badge/github.com/eng-abdelrahman-mostafa/egypay/go.svg)](https://pkg.go.dev/github.com/eng-abdelrahman-mostafa/egypay/go)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/LICENSE)

The Go implementation of [egypay](https://github.com/Eng-Abdelrahman-Mostafa/egypay): Egyptian and
international payment gateways for [Laravel Go](https://go.laravel.com) 0.4 applications (Go 1.27).

> **Status: in progress.** This module reserves the import path; it doesn't process payments yet. Progress
> per feature: [PARITY.md](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/spec/parity/PARITY.md).

```sh
go get github.com/eng-abdelrahman-mostafa/egypay/go
```

It implements the same [specification](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/spec)
as the Rust and PHP packages and creates the same [database tables](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/spec/schema.yaml).

Releases are tagged `go/vX.Y.Z` in the main repository (the Go toolchain's convention for a module in a
subdirectory).

## Support

egypay is free and MIT-licensed. If it saves you time, you can support its development:
[one-time contribution](https://mostafawave675.gumroad.com/l/hodmrb) (pay what you want) or
[monthly sponsorship](https://mostafawave675.gumroad.com/l/avbnlr).

## License

MIT
