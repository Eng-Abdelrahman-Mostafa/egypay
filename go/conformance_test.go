package egypay_test

import (
	"context"
	"fmt"
	"os"
	"testing"

	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
)

func TestMain(m *testing.M) {
	code := m.Run()
	if err := conformance.Write(); err != nil {
		fmt.Fprintln(os.Stderr, "conformance report:", err)
		code = 1
	}
	os.Exit(code)
}

// TestVectors runs every vector whose operation the Go dispatcher has. Vectors of
// operations not ported yet are left out of the report (the parity check lists them).
func TestVectors(t *testing.T) {
	handlers := conformance.Handlers()
	suites, err := vectors.Load()
	if err != nil {
		t.Fatal(err)
	}
	all := map[string]bool{}
	complete := true
	for _, s := range suites {
		for _, c := range s.Cases {
			all[c.Operation] = true
			if _, ok := handlers[c.Operation]; !ok {
				continue
			}
			t.Run(c.ID, func(t *testing.T) {
				msg := vectors.RunCase(context.Background(), handlers, c)
				if msg == vectors.ErrNotPorted.Error() {
					complete = false
					t.Skip(msg)
				}
				if msg != "" {
					conformance.Fail(c.ID, msg)
					t.Error(msg)
					return
				}
				conformance.Pass(c.ID)
			})
		}
	}
	for op := range all {
		if _, ok := handlers[op]; !ok {
			complete = false
		}
	}
	if complete {
		conformance.Operations(handlers.Operations())
	}
}
