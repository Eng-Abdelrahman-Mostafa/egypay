package settingsvec

import (
	"context"
	"fmt"
	"os"
	"sync"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
	"github.com/eng-abdelrahman-mostafa/egypay/go/settings"
)

func init() {
	vectors.RegisterHandlers(vectors.Handlers{
		"crypt.decrypt":            cryptDecrypt,
		"php.serialize":            phpSerialize,
		"php.unserialize":          phpUnserialize,
		"settings.looks_encrypted": looksEncrypted,
		"settings.credentials":     credentials,
	})
}

func cryptDecrypt(_ context.Context, c *vectors.Case) (any, error) {
	crypt, err := settings.NewCrypt(vectors.Str(c.Input, "app_key"))
	if err != nil {
		return nil, err
	}
	payload := vectors.Str(c.Input, "payload")
	var value any
	if serialized, _ := c.Input["serialized"].(bool); serialized {
		value, err = crypt.Decrypt(payload)
	} else {
		value, err = crypt.DecryptString(payload)
	}
	if err != nil {
		return vectors.ErrorJSON(err), nil
	}
	return map[string]any{"value": value}, nil
}

func phpSerialize(_ context.Context, c *vectors.Case) (any, error) {
	// The loaded input lost its object key order, which the serialized form keeps: read the
	// case's value again from the suite file with an order-preserving decoder.
	value, err := orderedInput(c, "value")
	if err != nil {
		return nil, err
	}
	text, err := settings.Serialize(value)
	if err != nil {
		return vectors.ErrorJSON(err), nil
	}
	return map[string]any{"serialized": text}, nil
}

func phpUnserialize(_ context.Context, c *vectors.Case) (any, error) {
	value, err := settings.Unserialize(vectors.Str(c.Input, "serialized"))
	if err != nil {
		return vectors.ErrorJSON(err), nil
	}
	return map[string]any{"value": value}, nil
}

func looksEncrypted(_ context.Context, c *vectors.Case) (any, error) {
	return map[string]any{"encrypted": settings.LooksEncrypted(vectors.Str(c.Input, "value"))}, nil
}

func credentialMap(value map[string]any) *settings.CredentialMap {
	m := settings.NewCredentialMap(vectors.Str(value, "group"))
	fields, _ := value["fields"].([]any)
	for _, f := range fields {
		field, _ := f.(map[string]any)
		key, property := vectors.Str(field, "key"), vectors.Str(field, "property")
		switch kind := vectors.Str(field, "kind"); kind {
		case "option":
			m.Field(key, property)
		case "secret":
			m.Secret(key, property)
		case "encrypted":
			m.Encrypted(key, property)
		case "maybe_encrypted":
			m.MaybeEncrypted(key, property)
		default:
			panic("unknown field kind " + kind)
		}
	}
	if p, ok := value["mode"].(string); ok {
		m.ModeField(p)
	}
	if p, ok := value["enabled"].(string); ok {
		m.EnabledField(p)
	}
	if d, ok := value["driver"].(string); ok {
		m.Driver(d)
	}
	return m
}

func credentials(ctx context.Context, c *vectors.Case) (any, error) {
	provider := settings.NewMemoryProvider()
	rows, _ := c.Input["rows"].([]any)
	for _, r := range rows {
		row, _ := r.(map[string]any)
		value, err := settings.DecodeJSON([]byte(vectors.Str(row, "payload")))
		if err != nil {
			return nil, fmt.Errorf("payload is not JSON: %w", err)
		}
		owner, _ := row["owner"].(string)
		locked, _ := row["locked"].(bool)
		provider.Set(gateway.Owner(owner), vectors.Str(row, "group"), vectors.Str(row, "name"),
			settings.Value{Value: value, Locked: locked})
	}
	crypt, err := settings.NewCrypt(vectors.Str(c.Input, "app_key"))
	if err != nil {
		return nil, err
	}
	name := vectors.Str(c.Input, "name")
	inherit, _ := c.Input["inherit_central"].(bool)
	reader := settings.NewCredentials(provider).
		Map(name, credentialMap(vectors.Obj(c.Input, "map"))).
		WithCrypt(crypt).
		InheritCentral(inherit)
	owner, _ := c.Input["owner"].(string)
	config, err := reader.Read(ctx, gateway.Owner(owner), name, nil)
	if err != nil {
		return vectors.ErrorJSON(err), nil
	}
	return map[string]any{"result": vectors.ConfigJSON(config)}, nil
}

var ordered sync.Map // suite path → map[case id]input (*settings.Map)

// orderedInput is input key of c, decoded from the suite file with object key order kept.
func orderedInput(c *vectors.Case, key string) (any, error) {
	cached, ok := ordered.Load(c.Suite.Path)
	if !ok {
		data, err := os.ReadFile(c.Suite.Path)
		if err != nil {
			return nil, err
		}
		raw, err := settings.DecodeJSON(data)
		if err != nil {
			return nil, fmt.Errorf("%s: %w", c.Suite.Path, err)
		}
		inputs := map[string]*settings.Map{}
		suite, _ := raw.(*settings.Map)
		if suite != nil {
			list, _ := suite.Get("cases")
			cases, _ := list.([]any)
			for _, item := range cases {
				one, _ := item.(*settings.Map)
				if one == nil {
					continue
				}
				id, _ := one.Get("id")
				input, _ := one.Get("input")
				if s, ok := id.(string); ok {
					inputs[s], _ = input.(*settings.Map)
				}
			}
		}
		cached, _ = ordered.LoadOrStore(c.Suite.Path, inputs)
	}
	input := cached.(map[string]*settings.Map)[c.ID]
	if input == nil {
		return nil, fmt.Errorf("case %s has no input in %s", c.ID, c.Suite.Path)
	}
	value, _ := input.Get(key)
	return value, nil
}
