package vectors

import (
	"context"
	"database/sql"
	"fmt"
	"os"
	"strings"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/testdb"
	"github.com/eng-abdelrahman-mostafa/egypay/go/migrations"
)

// SchemaHandlers runs db.schema: migrate a fresh database and read its catalogue. Engines that
// aren't configured fail their case.
func SchemaHandlers() Handlers {
	return Handlers{"db.schema": func(ctx context.Context, c *Case) (any, error) {
		return Snapshot(ctx, Str(c.Input, "engine"))
	}}
}

// Snapshot migrates a fresh database of engine and reads its schema.
func Snapshot(ctx context.Context, engine string) (any, error) {
	if _, ok := testdb.Server(engine); !ok {
		return nil, fmt.Errorf("%w: %s is not configured in this run", ErrNotPorted, engine)
	}
	dir, err := os.MkdirTemp("", "egypay-schema")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(dir)
	conn, name, cleanup, err := testdb.Fresh(ctx, engine, dir)
	if err != nil {
		return nil, err
	}
	defer cleanup()
	for _, list := range [][]db.Migration{migrations.SettingsTable(), migrations.All()} {
		if _, err := (db.Migrator{DB: conn, Migrations: list}).Migrate(ctx); err != nil {
			return nil, err
		}
	}
	return readSchema(ctx, conn, engine, name)
}

func rows(ctx context.Context, conn *db.DB, query string) ([][]*string, error) {
	r, err := conn.QueryContext(ctx, query)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", query, err)
	}
	defer r.Close()
	cols, _ := r.Columns()
	var out [][]*string
	for r.Next() {
		values := make([]sql.NullString, len(cols))
		ptrs := make([]any, len(cols))
		for i := range values {
			ptrs[i] = &values[i]
		}
		if err := r.Scan(ptrs...); err != nil {
			return nil, err
		}
		row := make([]*string, len(cols))
		for i, v := range values {
			if v.Valid {
				s := v.String
				row[i] = &s
			}
		}
		out = append(out, row)
	}
	return out, r.Err()
}

func opt(s *string) any {
	if s == nil {
		return nil
	}
	return *s
}

func is(s *string, v string) bool { return s != nil && *s == v }

func val(s *string) string {
	if s == nil {
		return ""
	}
	return *s
}

func readSchema(ctx context.Context, conn *db.DB, engine, database string) (any, error) {
	var q string
	switch engine {
	case "sqlite":
		q = "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name"
	case "postgres":
		q = "SELECT CAST(table_name AS TEXT) FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name"
	default:
		q = fmt.Sprintf("SELECT CAST(TABLE_NAME AS CHAR) FROM information_schema.TABLES WHERE TABLE_SCHEMA = '%s' ORDER BY TABLE_NAME", database)
	}
	tables, err := rows(ctx, conn, q)
	if err != nil {
		return nil, err
	}
	out := map[string]any{}
	for _, t := range tables {
		table := val(t[0])
		if table == "migrations" {
			continue
		}
		columns := []any{}
		indexes := []any{}
		switch engine {
		case "sqlite":
			rs, err := rows(ctx, conn, fmt.Sprintf(`SELECT name, type, CAST("notnull" AS TEXT), dflt_value, CAST(pk AS TEXT) FROM pragma_table_info('%s') ORDER BY cid`, table))
			if err != nil {
				return nil, err
			}
			for _, r := range rs {
				columns = append(columns, map[string]any{"name": opt(r[0]), "type": strings.ToLower(val(r[1])),
					"nullable": is(r[2], "0") && is(r[4], "0"), "default": opt(r[3]), "primary": !is(r[4], "0")})
			}
			list, err := rows(ctx, conn, fmt.Sprintf(`SELECT name, CAST("unique" AS TEXT), origin FROM pragma_index_list('%s') ORDER BY name`, table))
			if err != nil {
				return nil, err
			}
			for _, r := range list {
				cols, err := rows(ctx, conn, fmt.Sprintf("SELECT name FROM pragma_index_info('%s') ORDER BY seqno", val(r[0])))
				if err != nil {
					return nil, err
				}
				names := []any{}
				for _, c := range cols {
					if c[0] != nil {
						names = append(names, *c[0])
					}
				}
				var name any = val(r[0])
				if !is(r[2], "c") {
					name = "(" + val(r[2]) + ")"
				}
				indexes = append(indexes, map[string]any{"name": name, "columns": names, "unique": is(r[1], "1")})
			}
		case "postgres":
			rs, err := rows(ctx, conn, fmt.Sprintf("SELECT CAST(column_name AS TEXT), CAST(data_type AS TEXT), CAST(character_maximum_length AS TEXT), CAST(numeric_precision AS TEXT), CAST(numeric_scale AS TEXT), CAST(is_nullable AS TEXT), CAST(column_default AS TEXT) FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '%s' ORDER BY ordinal_position", table))
			if err != nil {
				return nil, err
			}
			for _, r := range rs {
				kind := val(r[1])
				if r[2] != nil {
					kind = fmt.Sprintf("%s(%s)", kind, *r[2])
				} else if kind == "numeric" && r[3] != nil && r[4] != nil {
					kind = fmt.Sprintf("numeric(%s,%s)", *r[3], *r[4])
				}
				columns = append(columns, map[string]any{"name": opt(r[0]), "type": kind, "nullable": is(r[5], "YES"), "default": opt(r[6])})
			}
			list, err := rows(ctx, conn, fmt.Sprintf("SELECT CAST(i.relname AS TEXT), CAST(ix.indisunique AS TEXT), CAST(ix.indisprimary AS TEXT), array_to_string(ARRAY(SELECT CAST(a.attname AS TEXT) FROM unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord) JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum ORDER BY k.ord), ',') FROM pg_index ix JOIN pg_class t ON t.oid = ix.indrelid JOIN pg_class i ON i.oid = ix.indexrelid JOIN pg_namespace n ON n.oid = t.relnamespace WHERE n.nspname = 'public' AND t.relname = '%s' ORDER BY i.relname", table))
			if err != nil {
				return nil, err
			}
			for _, r := range list {
				var name any = opt(r[0])
				if is(r[2], "true") {
					name = "(primary)"
				}
				indexes = append(indexes, map[string]any{"name": name, "columns": split(val(r[3])), "unique": is(r[1], "true")})
			}
		default:
			rs, err := rows(ctx, conn, fmt.Sprintf("SELECT CAST(COLUMN_NAME AS CHAR), CAST(COLUMN_TYPE AS CHAR), CAST(IS_NULLABLE AS CHAR), CAST(COLUMN_DEFAULT AS CHAR), CAST(EXTRA AS CHAR) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '%s' AND TABLE_NAME = '%s' ORDER BY ORDINAL_POSITION", database, table))
			if err != nil {
				return nil, err
			}
			for _, r := range rs {
				columns = append(columns, map[string]any{"name": opt(r[0]), "type": opt(r[1]), "nullable": is(r[2], "YES"), "default": opt(r[3]), "extra": val(r[4])})
			}
			list, err := rows(ctx, conn, fmt.Sprintf("SELECT CAST(INDEX_NAME AS CHAR), CAST(NON_UNIQUE AS CHAR), CAST(GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS CHAR) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = '%s' AND TABLE_NAME = '%s' GROUP BY INDEX_NAME, NON_UNIQUE ORDER BY INDEX_NAME", database, table))
			if err != nil {
				return nil, err
			}
			for _, r := range list {
				var name any = opt(r[0])
				if is(r[0], "PRIMARY") {
					name = "(primary)"
				}
				indexes = append(indexes, map[string]any{"name": name, "columns": split(val(r[2])), "unique": is(r[1], "0")})
			}
		}
		out[table] = map[string]any{"columns": columns, "indexes": indexes}
	}
	return out, nil
}

func split(s string) []any {
	out := []any{}
	for _, p := range strings.Split(s, ",") {
		out = append(out, p)
	}
	return out
}
