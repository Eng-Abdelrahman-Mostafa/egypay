// Package spec embeds the provider fixtures and reference data of the egypay specification,
// copied from spec/ by spec/tools/sync.py (do not edit the copies).
package spec

import "embed"

// Files holds fixtures/** and data/**.
//
//go:embed fixtures data
var Files embed.FS
