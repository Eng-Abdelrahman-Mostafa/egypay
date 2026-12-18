package routing

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"
)

// The embedded country→currency table is a copy of spec/data/country-currency.json (go:embed
// can't reach outside the package); this keeps the two identical.
func TestCountryCurrencyTableMatchesTheSpec(t *testing.T) {
	spec, err := os.ReadFile(filepath.Join("..", "..", "spec", "data", "country-currency.json"))
	if err != nil {
		t.Skipf("spec data not available: %v", err)
	}
	local, err := os.ReadFile("country-currency.json")
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(spec, local) {
		t.Fatal("go/routing/country-currency.json differs from spec/data/country-currency.json; copy it again")
	}
}
