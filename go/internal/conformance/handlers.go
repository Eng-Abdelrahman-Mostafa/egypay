package conformance

import (
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors/drivervec"
)

// extra holds handlers other packages contribute (drivers, persistence).
var extra = vectors.Handlers{}

// Register adds handlers to the dispatcher.
func Register(h vectors.Handlers) { mu.Lock(); extra.Merge(h); mu.Unlock() }

// Handlers is the whole dispatcher.
func Handlers() vectors.Handlers {
	mu.Lock()
	defer mu.Unlock()
	return vectors.CoreHandlers().Merge(drivervec.Handlers()).Merge(extra)
}

func init() { Register(vectors.SchemaHandlers()) }
