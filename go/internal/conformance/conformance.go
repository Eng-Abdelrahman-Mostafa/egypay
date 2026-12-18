// Package conformance collects what one test run proved: the vector cases and the scenario ids
// that passed, and writes the report spec/tools/parity/parity.py checks.
package conformance

import (
	"os"
	"path/filepath"
	"sort"
	"sync"
	"testing"

	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
)

// ImplVersion is the Go module's version the report names.
const ImplVersion = "0.1.0"

var (
	mu        sync.Mutex
	passed    = map[string]bool{}
	scenarios = map[string]bool{}
	failed    []vectors.Failure
	ops       []string
)

// Pass records a passing vector id.
func Pass(id string) { mu.Lock(); passed[id] = true; mu.Unlock() }

// Fail records a failing vector id.
func Fail(id, message string) {
	mu.Lock()
	failed = append(failed, vectors.Failure{ID: id, Message: message})
	mu.Unlock()
}

// Operations records the dispatcher's operations (only when it registers every spec
// operation; a partial list would be reported as missing operations).
func Operations(list []string) { mu.Lock(); ops = list; mu.Unlock() }

// Scenario marks scenario ids as proven by t when t (and its subtests) pass.
func Scenario(t testing.TB, ids ...string) {
	t.Helper()
	t.Cleanup(func() {
		if t.Failed() || t.Skipped() {
			return
		}
		mu.Lock()
		for _, id := range ids {
			scenarios[id] = true
		}
		mu.Unlock()
	})
}

// ReportPath is EGYPAY_REPORT, or go/conformance-report.json.
func ReportPath() string {
	if p := os.Getenv("EGYPAY_REPORT"); p != "" {
		return p
	}
	return filepath.Join(vectors.Repo(), "go", "conformance-report.json")
}

// Write writes the report.
func Write() error {
	mu.Lock()
	defer mu.Unlock()
	report := struct {
		vectors.Report
		ScenariosPassed []string `json:"scenarios_passed"`
	}{}
	report.Impl = "go"
	report.ImplVersion = ImplVersion
	report.Spec = vectors.SpecVersion()
	report.Operations = ops
	for id := range passed {
		report.Passed = append(report.Passed, id)
	}
	sort.Strings(report.Passed)
	report.Failed = failed
	for id := range scenarios {
		report.ScenariosPassed = append(report.ScenariosPassed, id)
	}
	sort.Strings(report.ScenariosPassed)
	if report.Passed == nil {
		report.Passed = []string{}
	}
	if report.Failed == nil {
		report.Failed = []vectors.Failure{}
	}
	if report.ScenariosPassed == nil {
		report.ScenariosPassed = []string{}
	}
	return vectors.WriteJSON(ReportPath(), report)
}
