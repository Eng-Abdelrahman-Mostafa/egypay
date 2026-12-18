// Package drivervec registers each driver's signature and status_map functions with the vector
// runner, and the driver operations themselves.
package drivervec

import (
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
)

// Handlers are the driver operations and every registered signature/status_map function.
func Handlers() vectors.Handlers {
	return vectors.GatewayHandlers(drivers.Lookup).Merge(vectors.FuncHandlers())
}
