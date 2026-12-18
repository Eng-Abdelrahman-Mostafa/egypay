package gateway

import (
	"context"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"time"
)

// KeyStore fetches verification keys (PayPal's signing certificates) by URL.
type KeyStore interface {
	Fetch(ctx context.Context, driver, url string) ([]byte, error)
}

// StaticKeyStore answers from a fixed set of URLs (tests).
type StaticKeyStore map[string][]byte

// Fetch returns the key for url or an http error.
func (s StaticKeyStore) Fetch(_ context.Context, driver, url string) ([]byte, error) {
	if b, ok := s[url]; ok {
		return b, nil
	}
	return nil, ErrHTTP(driver, "no key for "+url, false, false)
}

// HTTPKeyStore fetches keys over https, caches them for a day and rate-limits fetches (10 a
// minute), without following redirects.
type HTTPKeyStore struct {
	mu        sync.Mutex
	cache     map[string]cachedKey
	fetches   []time.Time
	TTL       time.Duration
	PerMinute int
	Client    *http.Client
}

type cachedKey struct {
	at    time.Time
	bytes []byte
}

// NewHTTPKeyStore is a store with the defaults.
func NewHTTPKeyStore() *HTTPKeyStore {
	return &HTTPKeyStore{cache: map[string]cachedKey{}, TTL: 24 * time.Hour, PerMinute: 10,
		Client: &http.Client{Timeout: 10 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		}}}
}

// Fetch returns the cached key or fetches it.
func (s *HTTPKeyStore) Fetch(ctx context.Context, driver, url string) ([]byte, error) {
	unavailable := func(message string) error { return ErrHTTP(driver, message, false, false) }
	s.mu.Lock()
	if c, ok := s.cache[url]; ok && time.Since(c.at) < s.TTL {
		s.mu.Unlock()
		return c.bytes, nil
	}
	if !strings.HasPrefix(url, "https://") {
		s.mu.Unlock()
		return nil, unavailable("key URLs must be https")
	}
	var recent []time.Time
	for _, at := range s.fetches {
		if time.Since(at) < time.Minute {
			recent = append(recent, at)
		}
	}
	if len(recent) >= s.PerMinute {
		s.fetches = recent
		s.mu.Unlock()
		return nil, unavailable("too many key fetches; retry later")
	}
	s.fetches = append(recent, time.Now())
	s.mu.Unlock()

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return nil, unavailable(err.Error())
	}
	res, err := s.Client.Do(req)
	if err != nil {
		return nil, unavailable("fetching the signing certificate failed: " + err.Error())
	}
	defer res.Body.Close()
	if res.StatusCode < 200 || res.StatusCode >= 300 {
		return nil, unavailable(fmt.Sprintf("fetching the signing certificate answered %d", res.StatusCode))
	}
	buf := make([]byte, 64*1024+1)
	n := 0
	for n < len(buf) {
		m, err := res.Body.Read(buf[n:])
		n += m
		if err != nil {
			break
		}
	}
	if n > 64*1024 {
		return nil, unavailable("the signing certificate is too large")
	}
	out := append([]byte(nil), buf[:n]...)
	s.mu.Lock()
	s.cache[url] = cachedKey{at: time.Now(), bytes: out}
	s.mu.Unlock()
	return out, nil
}
