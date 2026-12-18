package drivervec

import (
	"context"
	"os"
	"path/filepath"
	"strconv"
	"sync"

	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/paypal"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
)

func init() {
	drivers.Register("paypal", func() gateway.Gateway { return paypal.New() })
	vectors.RegisterHandlers(vectors.Handlers{
		"signature.paypal":       paypalSignature,
		"signature.paypal_crc32": paypalCRC32,
	})
}

// paypalRecordingKeys serves one certificate for any URL and records what was fetched.
type paypalRecordingKeys struct {
	certificate []byte
	mu          sync.Mutex
	fetched     []string
}

func (k *paypalRecordingKeys) Fetch(_ context.Context, _, url string) ([]byte, error) {
	k.mu.Lock()
	defer k.mu.Unlock()
	k.fetched = append(k.fetched, url)
	return k.certificate, nil
}

// paypalSignature verifies a delivery's transmission: {result, fetched, message?}.
func paypalSignature(ctx context.Context, c *vectors.Case) (any, error) {
	in := c.Input
	certificate, err := os.ReadFile(filepath.Join(vectors.Repo(), vectors.Str(in, "certificate")))
	if err != nil {
		return nil, err
	}
	keys := &paypalRecordingKeys{certificate: certificate}
	webhookID := vectors.Str(in, "webhook_id")
	config := gateway.NewDriverConfig("paypal").Option("webhook_id", webhookID)
	if in["mode"] == "live" {
		config.Mode = gateway.Live
	}
	if in["accept_simulator"] == true {
		config.Option("accept_simulator", "true")
	}
	body := vectors.Bytes(in["body_base64"])
	request := gateway.PostRequest(body)
	headers := vectors.StringMap(in, "headers")
	for name, value := range headers {
		request.WithHeader(name, value)
	}
	now, err := strconv.ParseInt(vectors.Str(in, "now"), 10, 64)
	if err != nil {
		return nil, err
	}
	result := paypal.VerifyTransmission(ctx, config, request, keys, now)
	out := map[string]any{"result": stripePaypalResult(result), "fetched": len(keys.fetched) > 0}
	if stripePaypalExpects(c, "message") {
		out["message"] = paypal.SignedMessage(headers["paypal-transmission-id"],
			headers["paypal-transmission-time"], webhookID, body)
	}
	return out, nil
}

// paypalCRC32 is the CRC-32 of a body: {crc32}.
func paypalCRC32(_ context.Context, c *vectors.Case) (any, error) {
	return map[string]any{"crc32": strconv.FormatUint(uint64(paypal.CRC32(vectors.Bytes(c.Input["body"]))), 10)}, nil
}
