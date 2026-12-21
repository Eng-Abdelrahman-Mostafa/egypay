import { defineConfig } from '@adonisjs/lucid';

/** The application's SQLite database (the file the test names). */
export function databaseConfig(filename: string) {
  return defineConfig({
    connection: 'sqlite',
    connections: {
      sqlite: { client: 'better-sqlite3', connection: { filename }, useNullAsDefault: true },
    },
  });
}
