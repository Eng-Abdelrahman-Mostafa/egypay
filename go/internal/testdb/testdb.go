// Package testdb opens fresh, throwaway databases for tests: SQLite always, MySQL and PostgreSQL
// when EGYPAY_TEST_MYSQL_URL / EGYPAY_TEST_POSTGRES_URL name a server (a URL whose database
// part is replaced by a new database per call).
package testdb

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"

	"go.laravel.com/db"
	"go.laravel.com/db/mysql"
	"go.laravel.com/db/postgres"
	"go.laravel.com/db/sqlite"
)

// Drivers are the engines' drivers.
var Drivers = []db.Driver{sqlite.Driver, mysql.Driver, postgres.Driver}

// Engines are the engine names.
var Engines = []string{"sqlite", "mysql", "postgres"}

// Server is the server URL of an engine ("" when not configured; sqlite is always available).
func Server(engine string) (string, bool) {
	switch engine {
	case "sqlite":
		return "", true
	case "mysql":
		u := os.Getenv("EGYPAY_TEST_MYSQL_URL")
		return u, u != ""
	case "postgres":
		u := os.Getenv("EGYPAY_TEST_POSTGRES_URL")
		return u, u != ""
	}
	return "", false
}

var next atomic.Uint64

// Fresh is a new empty database on engine, and a cleanup that drops it.
func Fresh(ctx context.Context, engine, dir string) (*db.DB, string, func(), error) {
	server, ok := Server(engine)
	if !ok {
		return nil, "", nil, fmt.Errorf("%s is not configured", engine)
	}
	name := fmt.Sprintf("egypay_go_%d_%d", os.Getpid(), next.Add(1))
	if engine == "sqlite" {
		path := filepath.Join(dir, name+".sqlite")
		conn, err := db.Open(db.Config{URL: "sqlite:" + path, MaxConnections: 10}, Drivers...)
		if err != nil {
			return nil, "", nil, err
		}
		return conn, name, func() { conn.Close(); os.Remove(path) }, nil
	}
	admin, err := db.Open(db.Config{URL: server, MaxConnections: 2}, Drivers...)
	if err != nil {
		return nil, "", nil, err
	}
	if _, err := admin.Exec(ctx, "CREATE DATABASE "+name); err != nil {
		admin.Close()
		return nil, "", nil, err
	}
	conn, err := db.Open(db.Config{URL: WithDatabase(server, name), MaxConnections: 20}, Drivers...)
	if err != nil {
		admin.Close()
		return nil, "", nil, err
	}
	return conn, name, func() {
		conn.Close()
		_, _ = admin.Exec(context.Background(), "DROP DATABASE "+name)
		admin.Close()
	}, nil
}

// WithDatabase replaces a URL's database.
func WithDatabase(server, name string) string {
	base, query, _ := strings.Cut(server, "?")
	i := strings.LastIndex(base, "/")
	if i < len("postgres://") {
		base += "/"
		i = len(base) - 1
	}
	out := base[:i+1] + name
	if query != "" {
		out += "?" + query
	}
	return out
}
