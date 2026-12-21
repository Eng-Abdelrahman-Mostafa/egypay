/**
 * Reads a database's tables, columns and indexes from the engine's catalogue, the way
 * spec/behaviour/persistence.md (Schema snapshots) describes, for the db.schema vectors.
 */
import type { Knex } from 'knex';
import { centralMigrations, migrate, settingsTableMigrations } from '../../src/migrations/index.js';
import { rawRows } from '../../src/migrations/dialect.js';
import { type Engine, fresh } from './testdb.js';

type Cell = string | null;
type Snapshot = Record<string, { columns: Record<string, unknown>[]; indexes: Record<string, unknown>[] }>;

/** A query's rows as text cells, in the select list's order (every column aliased c0, c1, ...). */
async function rows(knex: Knex, sql: string): Promise<Cell[][]> {
  const out: Cell[][] = [];
  for (const row of await rawRows(knex, sql)) {
    const cells: Cell[] = [];
    for (let i = 0; `c${i}` in row; i++) {
      const v = row[`c${i}`];
      cells.push(v === null || v === undefined ? null : Buffer.isBuffer(v) ? v.toString('utf8') : String(v));
    }
    out.push(cells);
  }
  return out;
}

const val = (s: Cell): string => s ?? '';
const split = (s: string): string[] => s.split(',');

/** Migrates a fresh database of engine (the settings table, then the central set) and reads it. */
export async function snapshot(engine: Engine): Promise<Snapshot> {
  const db = await fresh(engine);
  try {
    for (const list of [settingsTableMigrations(), centralMigrations()]) await migrate(db.knex, list);
    return await readSchema(db.knex, engine, db.name);
  } finally {
    await db.cleanup();
  }
}

/** Every table but `migrations`, by name, as {columns, indexes}. */
export async function readSchema(knex: Knex, engine: Engine, database: string): Promise<Snapshot> {
  let q: string;
  switch (engine) {
    case 'sqlite':
      q = "SELECT name AS c0 FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name";
      break;
    case 'postgres':
      q = "SELECT CAST(table_name AS TEXT) AS c0 FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name";
      break;
    default:
      q = `SELECT CAST(TABLE_NAME AS CHAR) AS c0 FROM information_schema.TABLES WHERE TABLE_SCHEMA = '${database}' ORDER BY TABLE_NAME`;
  }
  const out: Snapshot = {};
  for (const [t] of await rows(knex, q)) {
    const table = val(t);
    if (table === 'migrations') continue;
    const columns: Record<string, unknown>[] = [];
    const indexes: Record<string, unknown>[] = [];
    switch (engine) {
      case 'sqlite': {
        const rs = await rows(
          knex,
          `SELECT name AS c0, type AS c1, CAST("notnull" AS TEXT) AS c2, dflt_value AS c3, CAST(pk AS TEXT) AS c4 FROM pragma_table_info('${table}') ORDER BY cid`,
        );
        for (const r of rs) {
          columns.push({ name: r[0], type: val(r[1]).toLowerCase(), nullable: r[2] === '0' && r[4] === '0', default: r[3], primary: r[4] !== '0' });
        }
        const list = await rows(knex, `SELECT name AS c0, CAST("unique" AS TEXT) AS c1, origin AS c2 FROM pragma_index_list('${table}') ORDER BY name`);
        for (const r of list) {
          const cols = await rows(knex, `SELECT name AS c0 FROM pragma_index_info('${val(r[0])}') ORDER BY seqno`);
          const names = cols.filter((c) => c[0] !== null).map((c) => c[0] as string);
          const name = r[2] === 'c' ? val(r[0]) : `(${val(r[2])})`;
          indexes.push({ name, columns: names, unique: r[1] === '1' });
        }
        break;
      }
      case 'postgres': {
        const rs = await rows(
          knex,
          `SELECT CAST(column_name AS TEXT) AS c0, CAST(data_type AS TEXT) AS c1, CAST(character_maximum_length AS TEXT) AS c2, CAST(numeric_precision AS TEXT) AS c3, CAST(numeric_scale AS TEXT) AS c4, CAST(is_nullable AS TEXT) AS c5, CAST(column_default AS TEXT) AS c6 FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '${table}' ORDER BY ordinal_position`,
        );
        for (const r of rs) {
          let kind = val(r[1]);
          if (r[2] !== null) kind = `${kind}(${r[2]})`;
          else if (kind === 'numeric' && r[3] !== null && r[4] !== null) kind = `numeric(${r[3]},${r[4]})`;
          columns.push({ name: r[0], type: kind, nullable: r[5] === 'YES', default: r[6] });
        }
        const list = await rows(
          knex,
          `SELECT CAST(i.relname AS TEXT) AS c0, CAST(ix.indisunique AS TEXT) AS c1, CAST(ix.indisprimary AS TEXT) AS c2, array_to_string(ARRAY(SELECT CAST(a.attname AS TEXT) FROM unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord) JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum ORDER BY k.ord), ',') AS c3 FROM pg_index ix JOIN pg_class t ON t.oid = ix.indrelid JOIN pg_class i ON i.oid = ix.indexrelid JOIN pg_namespace n ON n.oid = t.relnamespace WHERE n.nspname = 'public' AND t.relname = '${table}' ORDER BY i.relname`,
        );
        for (const r of list) {
          indexes.push({ name: r[2] === 'true' ? '(primary)' : r[0], columns: split(val(r[3])), unique: r[1] === 'true' });
        }
        break;
      }
      default: {
        const rs = await rows(
          knex,
          `SELECT CAST(COLUMN_NAME AS CHAR) AS c0, CAST(COLUMN_TYPE AS CHAR) AS c1, CAST(IS_NULLABLE AS CHAR) AS c2, CAST(COLUMN_DEFAULT AS CHAR) AS c3, CAST(EXTRA AS CHAR) AS c4 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '${database}' AND TABLE_NAME = '${table}' ORDER BY ORDINAL_POSITION`,
        );
        for (const r of rs) {
          columns.push({ name: r[0], type: r[1], nullable: r[2] === 'YES', default: r[3], extra: val(r[4]) });
        }
        const list = await rows(
          knex,
          `SELECT CAST(INDEX_NAME AS CHAR) AS c0, CAST(NON_UNIQUE AS CHAR) AS c1, CAST(GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS CHAR) AS c2 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = '${database}' AND TABLE_NAME = '${table}' GROUP BY INDEX_NAME, NON_UNIQUE ORDER BY INDEX_NAME`,
        );
        for (const r of list) {
          indexes.push({ name: r[0] === 'PRIMARY' ? '(primary)' : r[0], columns: split(val(r[2])), unique: r[1] === '0' });
        }
      }
    }
    out[table] = { columns, indexes };
  }
  return out;
}
