package vectors

import (
	"context"
	"fmt"
	"sync"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Func is a public function a signature or status_map case names in `input.function`: it
// returns the named outputs, compared key for key with `expected`.
type Func func(input map[string]any) (map[string]any, error)

var (
	funcsMu sync.Mutex
	funcs   = map[string]map[string]Func{}
)

// RegisterFuncs adds the functions of an operation (such as signature.paymob).
func RegisterFuncs(operation string, table map[string]Func) {
	funcsMu.Lock()
	defer funcsMu.Unlock()
	if funcs[operation] == nil {
		funcs[operation] = map[string]Func{}
	}
	for k, v := range table {
		funcs[operation][k] = v
	}
}

// FuncHandlers are the handlers of every registered signature/status_map operation.
func FuncHandlers() Handlers {
	funcsMu.Lock()
	defer funcsMu.Unlock()
	h := Handlers{}
	for op, table := range funcs {
		h[op] = func(_ context.Context, c *Case) (any, error) {
			name := Str(c.Input, "function")
			f, ok := table[name]
			if !ok {
				return nil, fmt.Errorf("%s: no function `%s`", op, name)
			}
			out, err := f(c.Input)
			if err != nil {
				if _, isGateway := err.(*gateway.Error); isGateway {
					return map[string]any{"error": gateway.AsError(err).CodeString()}, nil
				}
				return nil, err
			}
			return out, nil
		}
	}
	return h
}

// Signed is {"message": m}, plus {"signature": sign(key, m)} when the case gives a key.
func Signed(message string, input map[string]any, sign func(key, message []byte) string) map[string]any {
	out := map[string]any{"message": message}
	if key, ok := input["key"].(string); ok {
		out["signature"] = sign([]byte(key), []byte(message))
	}
	return out
}

// StringMap is an object of strings.
func StringMap(input map[string]any, key string) map[string]string {
	out := map[string]string{}
	for k, v := range Obj(input, key) {
		s, ok := v.(string)
		if !ok {
			panic(fmt.Sprintf("`input.%s.%s` must be a string", key, k))
		}
		out[k] = s
	}
	return out
}

var (
	extraMu sync.Mutex
	extra   = Handlers{}
)

// RegisterHandlers adds operation handlers (from a package's init).
func RegisterHandlers(h Handlers) {
	extraMu.Lock()
	defer extraMu.Unlock()
	extra.Merge(h)
}

// RegisteredHandlers are the handlers added with RegisterHandlers.
func RegisteredHandlers() Handlers {
	extraMu.Lock()
	defer extraMu.Unlock()
	return Handlers{}.Merge(extra)
}
