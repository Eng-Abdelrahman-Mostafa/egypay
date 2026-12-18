package egypay

import (
	"context"
	"encoding/json"
	"strings"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/settings"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// TenantRows is where [DatabaseSettings] keeps a tenant's rows.
type TenantRows int

const (
	// TenantRowsAuto is TenantRowsTenantDatabase when the settings were given a
	// [TenantDatabases] that returns a database for the tenant, TenantRowsCentralTable otherwise.
	TenantRowsAuto TenantRows = iota
	// TenantRowsTenantDatabase keeps them in the `settings` table of the tenant's own database,
	// under the plain group name, as stancl/tenancy + spatie/laravel-settings applications do.
	TenantRowsTenantDatabase
	// TenantRowsCentralTable keeps them in the central table, under the group name made from
	// the tenant template (`tenant:{tenant}:{group}` by default), since the table has no tenant
	// column.
	TenantRowsCentralTable
)

// DatabaseSettings are setting values in a spatie/laravel-settings table: one row per property
// (`group`, `name`, `locked`, `payload`), `payload` holding the JSON-encoded value (`"EGP"`,
// `true`, `15`) as spatie writes it. Central values are the rows of the group in the central
// database. A tenant's values are, per [TenantRows], the rows of the group in its own database
// or the rows of group `tenant:<id>:<group>` in the central table. A row's `locked` makes a
// central value final for tenants. It implements [settings.Provider].
//
// An application migrated from PHP keeps using its table; a new one can create it with
// migrations.SettingsTable.
type DatabaseSettings struct {
	table       string
	conn        *db.DB
	tenants     TenantDatabases
	tenantRows  TenantRows
	tenantGroup string
}

// NewDatabaseSettings reads the `settings` table; central rows on the connection the caller's
// context carries (egypay binds its database when it resolves credentials).
func NewDatabaseSettings() *DatabaseSettings {
	return &DatabaseSettings{table: "settings", tenantGroup: "tenant:{tenant}:{group}"}
}

// Table reads another table (letters, digits, `_` and `.`); it panics on an invalid name.
func (s *DatabaseSettings) Table(table string) *DatabaseSettings {
	if table == "" || strings.IndexFunc(table, func(r rune) bool {
		return !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '_' || r == '.')
	}) >= 0 {
		panic("invalid settings table name `" + table + "`")
	}
	s.table = table
	return s
}

// Connection reads central rows (and central-table tenant rows) on conn instead of the caller's
// connection.
func (s *DatabaseSettings) Connection(conn *db.DB) *DatabaseSettings {
	s.conn = conn
	return s
}

// TenantDatabases gives each tenant's own database (database-per-tenant isolation); with
// TenantRowsAuto a tenant it returns a database for keeps its rows there.
func (s *DatabaseSettings) TenantDatabases(tenants TenantDatabases) *DatabaseSettings {
	s.tenants = tenants
	return s
}

// TenantRows sets where tenants' rows are.
func (s *DatabaseSettings) TenantRows(rows TenantRows) *DatabaseSettings {
	s.tenantRows = rows
	return s
}

// TenantGroup is the group name of a tenant's rows in the central table; {tenant} and {group}
// are replaced. Default `tenant:{tenant}:{group}`.
func (s *DatabaseSettings) TenantGroup(template string) *DatabaseSettings {
	s.tenantGroup = template
	return s
}

// place is the connection holding owner's rows of group and their group name there.
func (s *DatabaseSettings) place(ctx context.Context, owner gateway.Owner, group string) (*db.DB, string, error) {
	central := func() (*db.DB, error) {
		if s.conn != nil {
			return s.conn.Within(ctx), nil
		}
		var conn *db.DB
		var failure any
		func() {
			defer func() { failure = recover() }()
			conn = db.From(ctx)
		}()
		if failure != nil || conn == nil {
			return nil, gateway.ErrConfig("the settings table needs a database connection")
		}
		return conn, nil
	}
	if owner.IsCentral() {
		conn, err := central()
		return conn, group, err
	}
	if s.tenantRows != TenantRowsCentralTable && s.tenants != nil {
		if conn := s.tenants.TenantDatabase(ctx, owner.Key()); conn != nil {
			return conn.Within(ctx), group, nil
		}
	}
	if s.tenantRows == TenantRowsTenantDatabase {
		return nil, "", gateway.ErrNotFound("the database of tenant `" + owner.Key() + "`")
	}
	conn, err := central()
	name := strings.ReplaceAll(strings.ReplaceAll(s.tenantGroup, "{tenant}", owner.Key()), "{group}", group)
	return conn, name, err
}

func settingsGroupColumn(conn *db.DB) string {
	switch conn.Dialect() {
	case db.MySQL, db.MariaDB:
		return "`group`"
	}
	return `"group"`
}

func settingsJSONParam(conn *db.DB) string {
	switch conn.Dialect() {
	case db.Postgres, db.MySQL, db.MariaDB:
		return "CAST(? AS JSON)"
	}
	return "?"
}

func settingsPayloadText(conn *db.DB) string {
	switch conn.Dialect() {
	case db.MySQL, db.MariaDB:
		return "CAST(payload AS CHAR)"
	}
	return "CAST(payload AS TEXT)"
}

type settingRow struct {
	Name    string  `db:"name"`
	Payload *string `db:"payload"`
	Locked  int64   `db:"locked"`
}

// Load implements settings.Provider: the values of group stored for owner.
func (s *DatabaseSettings) Load(ctx context.Context, owner gateway.Owner, group string) (settings.Values, error) {
	conn, group, err := s.place(ctx, owner, group)
	if err != nil {
		return nil, err
	}
	query := "SELECT name, " + settingsPayloadText(conn) + " AS payload, CASE WHEN locked THEN 1 ELSE 0 END AS locked FROM " +
		s.table + " WHERE " + settingsGroupColumn(conn) + " = ?"
	rows, err := conn.Select[settingRow](ctx, query, group)
	if err != nil {
		return nil, store.Wrap(err)
	}
	out := settings.Values{}
	for _, row := range rows {
		var value any
		if row.Payload != nil {
			if value, err = gateway.DecodeJSON([]byte(*row.Payload)); err != nil {
				return nil, gateway.ErrConfig("settings row %s.%s: payload isn't JSON: %v", group, row.Name, err)
			}
		}
		out[row.Name] = settings.Value{Value: value, Locked: row.Locked != 0}
	}
	return out, nil
}

// Put stores group.name for owner (insert or replace), as an admin screen would.
func (s *DatabaseSettings) Put(ctx context.Context, owner gateway.Owner, group, name string, value any, locked bool) error {
	conn, group, err := s.place(ctx, owner, group)
	if err != nil {
		return err
	}
	payload, err := json.Marshal(value)
	if err != nil {
		return gateway.ErrConfig("setting %s.%s: %v", group, name, err)
	}
	result, err := conn.Exec(ctx, "UPDATE "+s.table+" SET payload = "+settingsJSONParam(conn)+", locked = ?, updated_at = CURRENT_TIMESTAMP WHERE "+
		settingsGroupColumn(conn)+" = ? AND name = ?", string(payload), locked, group, name)
	if err != nil {
		return store.Wrap(err)
	}
	if n, err := result.RowsAffected(); err == nil && n > 0 {
		return nil
	}
	// MySQL counts changed rows only: an unchanged value updates nothing but exists.
	found, err := conn.Select[int64](ctx, "SELECT 1 FROM "+s.table+" WHERE "+settingsGroupColumn(conn)+" = ? AND name = ?", group, name)
	if err != nil {
		return store.Wrap(err)
	}
	if len(found) > 0 {
		return nil
	}
	_, err = conn.Exec(ctx, "INSERT INTO "+s.table+" ("+settingsGroupColumn(conn)+", name, locked, payload, created_at, updated_at) VALUES (?, ?, ?, "+
		settingsJSONParam(conn)+", CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", group, name, locked, string(payload))
	return store.Wrap(err)
}

// Forget deletes group.name of owner.
func (s *DatabaseSettings) Forget(ctx context.Context, owner gateway.Owner, group, name string) error {
	conn, group, err := s.place(ctx, owner, group)
	if err != nil {
		return err
	}
	_, err = conn.Exec(ctx, "DELETE FROM "+s.table+" WHERE "+settingsGroupColumn(conn)+" = ? AND name = ?", group, name)
	return store.Wrap(err)
}

// SettingsCredentials resolves each owner's gateway configs from settings groups (see
// [settings.Credentials]); the configuration supplies each gateway's driver, mode and common
// options.
type SettingsCredentials struct {
	*settings.Credentials
}

// NewSettingsCredentials is a resolver reading credentials through provider (normally
// [NewDatabaseSettings]); map each gateway with Map.
func NewSettingsCredentials(provider settings.Provider) SettingsCredentials {
	return SettingsCredentials{settings.NewCredentials(provider)}
}

// Resolve implements CredentialsResolver.
func (c SettingsCredentials) Resolve(ctx context.Context, owner gateway.Owner, name string, base *Config) (*gateway.DriverConfig, error) {
	return c.Read(ctx, owner, name, base)
}
