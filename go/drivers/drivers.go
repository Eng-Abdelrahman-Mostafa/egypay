// Package drivers lists egypay's built-in drivers.
package drivers

import (
	"sync"

	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/paymob"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Names are the built-in drivers' names, in order.
var Names = []string{
	"paymob", "paymob_legacy", "fawry", "kashier", "geidea", "paysky", "opay", "fawaterak",
	"paytabs", "xpay", "myfatoorah", "stripe", "paypal", "fake",
}

var mu sync.Mutex

// constructors builds each built-in driver (filled in as drivers are added).
var constructors = map[string]func() gateway.Gateway{
	"paymob":        func() gateway.Gateway { return paymob.New() },
	"paymob_legacy": func() gateway.Gateway { return paymob.NewLegacy() },
	"fake":          func() gateway.Gateway { return fake.New() },
}

// Register adds a driver constructor under name: a custom driver, or a built-in one whose
// package registers itself. A later registration replaces an earlier one.
func Register(name string, build func() gateway.Gateway) {
	mu.Lock()
	defer mu.Unlock()
	constructors[name] = build
	for _, n := range Names {
		if n == name {
			return
		}
	}
	Names = append(Names, name)
}

// BuiltIn is a fresh instance of every built-in driver.
func BuiltIn() []gateway.Gateway {
	mu.Lock()
	defer mu.Unlock()
	out := make([]gateway.Gateway, 0, len(Names))
	for _, name := range Names {
		if build, ok := constructors[name]; ok {
			out = append(out, build())
		}
	}
	return out
}

// Lookup is a fresh instance of the built-in driver name.
func Lookup(name string) (gateway.Gateway, bool) {
	mu.Lock()
	build, ok := constructors[name]
	mu.Unlock()
	if !ok {
		return nil, false
	}
	return build(), true
}

// ConfigKeys are a built-in driver's settings (empty for unknown names).
func ConfigKeys(name string) gateway.ConfigKeys {
	if g, ok := Lookup(name); ok {
		return g.ConfigKeys()
	}
	return gateway.ConfigKeys{}
}
