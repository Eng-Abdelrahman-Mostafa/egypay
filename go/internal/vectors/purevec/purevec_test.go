package purevec_test

import (
	"context"
	"testing"

	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
	_ "github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors/purevec"
)

// TestPureSuites runs the routing, fx, fees and circuit suites against this package's handlers.
func TestPureSuites(t *testing.T) {
	handlers := vectors.RegisteredHandlers()
	suites, err := vectors.Load()
	if err != nil {
		t.Fatal(err)
	}
	var mine []*vectors.Suite
	for _, s := range suites {
		if _, ok := handlers[s.Operation]; ok {
			mine = append(mine, s)
		}
	}
	r := vectors.Run(context.Background(), handlers, mine)
	for _, f := range r.Failed {
		t.Errorf("%s: %s", f.ID, f.Message)
	}
	t.Logf("%d passed", len(r.Passed))
}
