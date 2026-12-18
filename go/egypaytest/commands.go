package egypaytest

import (
	"bytes"
	"context"
	"flag"
	"io"
	"strings"

	laravel "go.laravel.com"
	"go.laravel.com/console"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Command runs one of egypay's console commands ("egypay:reconcile --older-than 1") with the
// harness's context (its clock and database) and returns what it printed and its error.
func (h *Harness) Command(line string) (string, error) {
	h.T.Helper()
	return RunCommand(h.DBContext(), h.Egypay.Commands(), line)
}

// RunCommand runs the command line names among commands with ctx, its flags parsed from the
// rest of the line, and returns its output and error.
func RunCommand(ctx context.Context, commands []laravel.Command, line string) (string, error) {
	fields := strings.Fields(line)
	if len(fields) == 0 {
		return "", gateway.ErrInvalidRequest("no command")
	}
	for _, command := range commands {
		if command.Name() != fields[0] {
			continue
		}
		flags := flag.NewFlagSet(fields[0], flag.ContinueOnError)
		flags.SetOutput(io.Discard)
		if withFlags, ok := command.(interface{ Flags(*flag.FlagSet) }); ok {
			withFlags.Flags(flags)
		}
		if err := flags.Parse(fields[1:]); err != nil {
			return "", err
		}
		var out bytes.Buffer
		err := command.Run(ctx, console.New(strings.NewReader(""), &out, &out))
		return out.String(), err
	}
	return "", gateway.ErrInvalidRequest("no command `%s`", fields[0])
}
