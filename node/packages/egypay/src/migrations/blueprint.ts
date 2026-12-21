/**
 * The DDL each engine gets for a table definition, following the column types and statements of
 * Laravel's schema grammars (as the Go and Rust ports write them), so every port creates the same
 * columns, defaults and index names. Only the column kinds egypay's tables use are here.
 */
import type { Dialect } from './dialect.js';

/** The fractional digits of every time column (microseconds). */
const TIME_PRECISION = 6;

type Kind = 'bigIncrements' | 'increments' | 'bigInteger' | 'integer' | 'string' | 'text' | 'json' | 'boolean' | 'timestamp';

/** A column default: a raw SQL expression (numbers, booleans) or a string literal. */
type Default = { raw: string } | { text: string };

/** A column of a table definition; the modifiers chain. */
export class Column {
  isNullable = false;
  defaultValue: Default | undefined;

  constructor(
    readonly name: string,
    readonly kind: Kind,
    readonly length = 255,
  ) {}

  /** Allows NULL. */
  nullable(): this {
    this.isNullable = true;
    return this;
  }

  /** A string default, written as a quoted literal. */
  default(text: string): this {
    this.defaultValue = { text };
    return this;
  }

  /** A raw default expression (a number, a boolean), written as is. */
  defaultRaw(sql: string): this {
    this.defaultValue = { raw: sql };
    return this;
  }

  /** A numeric default, written unquoted (0, not '0'). */
  defaultNumber(n: number): this {
    return this.defaultRaw(String(n));
  }

  get autoIncrement(): boolean {
    return this.kind === 'bigIncrements' || this.kind === 'increments';
  }
}

type Command =
  | { kind: 'column'; column: Column }
  | { kind: 'rename'; from: string; to: string }
  | { kind: 'index'; unique: boolean; name: string; columns: string[] };

/** A table definition: columns, renames and indexes, in the order they were added. */
export class Blueprint {
  readonly commands: Command[] = [];

  constructor(readonly dialect: Dialect) {}

  private column(name: string, kind: Kind, length?: number): Column {
    const c = new Column(name, kind, length);
    this.commands.push({ kind: 'column', column: c });
    return c;
  }

  /** An auto-incrementing unsigned big integer primary key named id. */
  id(): Column {
    return this.column('id', 'bigIncrements');
  }

  /** An auto-incrementing unsigned integer primary key. */
  increments(name: string): Column {
    return this.column(name, 'increments');
  }

  bigInteger(name: string): Column {
    return this.column(name, 'bigInteger');
  }

  integer(name: string): Column {
    return this.column(name, 'integer');
  }

  /** A varchar column, 255 characters unless given. */
  string(name: string, length = 255): Column {
    return this.column(name, 'string', length);
  }

  text(name: string): Column {
    return this.column(name, 'text');
  }

  json(name: string): Column {
    return this.column(name, 'json');
  }

  boolean(name: string): Column {
    return this.column(name, 'boolean');
  }

  timestamp(name: string): Column {
    return this.column(name, 'timestamp');
  }

  /** A boolean column with a default: true/false on PostgreSQL, 1/0 elsewhere. */
  flag(name: string, value: boolean): Column {
    const c = this.boolean(name);
    if (this.dialect === 'postgres') return c.defaultRaw(String(value));
    return c.defaultRaw(value ? '1' : '0');
  }

  /** Nullable created_at and updated_at. */
  timestamps(): void {
    this.timestamp('created_at').nullable();
    this.timestamp('updated_at').nullable();
  }

  unique(name: string, ...columns: string[]): void {
    this.commands.push({ kind: 'index', unique: true, name, columns });
  }

  index(name: string, ...columns: string[]): void {
    this.commands.push({ kind: 'index', unique: false, name, columns });
  }

  renameColumn(from: string, to: string): void {
    this.commands.push({ kind: 'rename', from, to });
  }
}

/** An identifier quoted for the dialect. */
export function quote(dialect: Dialect, identifier: string): string {
  if (dialect === 'mysql') return '`' + identifier.replaceAll('`', '``') + '`';
  return '"' + identifier.replaceAll('"', '""') + '"';
}

function quoteAll(dialect: Dialect, identifiers: string[]): string {
  return identifiers.map((i) => quote(dialect, i)).join(', ');
}

/** A quoted SQL string; MySQL reads a backslash as an escape, so it is doubled there. */
export function literal(dialect: Dialect, text: string): string {
  const t = dialect === 'mysql' ? text.replaceAll('\\', '\\\\') : text;
  return "'" + t.replaceAll("'", "''") + "'";
}

function columnType(d: Dialect, c: Column): string {
  switch (c.kind) {
    case 'increments':
      return d === 'postgres' ? 'serial' : d === 'sqlite' ? 'integer' : 'int';
    case 'bigIncrements':
      return d === 'postgres' ? 'bigserial' : d === 'sqlite' ? 'integer' : 'bigint';
    case 'integer':
      return d === 'mysql' ? 'int' : 'integer';
    case 'bigInteger':
      return d === 'sqlite' ? 'integer' : 'bigint';
    case 'boolean':
      return d === 'postgres' ? 'boolean' : 'tinyint(1)';
    case 'string':
      return d === 'sqlite' ? 'varchar' : `varchar(${c.length})`;
    case 'text':
      return 'text';
    case 'json':
      return d === 'sqlite' ? 'text' : 'json';
    case 'timestamp':
      if (d === 'postgres') return `timestamp(${TIME_PRECISION}) without time zone`;
      return d === 'sqlite' ? 'datetime' : `datetime(${TIME_PRECISION})`;
  }
}

function defaultSql(d: Dialect, c: Column): string | undefined {
  const v = c.defaultValue;
  if (v === undefined) return undefined;
  return 'raw' in v ? v.raw : literal(d, v.text);
}

/** A column's definition: its name, type and modifiers. */
function columnSql(d: Dialect, c: Column): string {
  let sql = quote(d, c.name) + ' ' + columnType(d, c);
  const nullability = c.isNullable ? ' null' : ' not null';
  const def = defaultSql(d, c);
  switch (d) {
    case 'postgres':
      sql += nullability;
      if (def !== undefined) sql += ' default ' + def;
      if (c.autoIncrement) sql += ' primary key';
      break;
    case 'mysql':
      if (c.autoIncrement) sql += ' unsigned';
      sql += nullability;
      if (def !== undefined) sql += ' default ' + def;
      if (c.autoIncrement) sql += ' auto_increment primary key';
      break;
    case 'sqlite':
      if (c.autoIncrement) sql += ' primary key autoincrement';
      sql += nullability;
      if (def !== undefined) sql += ' default ' + def;
      break;
  }
  return sql;
}

function indexSql(d: Dialect, table: string, index: { unique: boolean; name: string; columns: string[] }): string {
  const t = quote(d, table);
  const name = quote(d, index.name);
  const columns = quoteAll(d, index.columns);
  if (d === 'mysql') return `alter table ${t} add ${index.unique ? 'unique' : 'index'} ${name} (${columns})`;
  if (d === 'sqlite') return `create ${index.unique ? 'unique ' : ''}index ${name} on ${t} (${columns})`;
  // A unique index is a constraint on PostgreSQL.
  if (index.unique) return `alter table ${t} add constraint ${name} unique (${columns})`;
  return `create index ${name} on ${t} (${columns})`;
}

/** The statements that create a table: the create table statement, then its indexes. */
export function createSql(table: string, b: Blueprint): string[] {
  const d = b.dialect;
  const columns: string[] = [];
  for (const c of b.commands) if (c.kind === 'column') columns.push(columnSql(d, c.column));
  const out = [`create table ${quote(d, table)} (${columns.join(', ')})`];
  for (const c of b.commands) {
    if (c.kind === 'index') out.push(indexSql(d, table, c));
    else if (c.kind === 'rename') throw new Error(`a new table can't rename the column \`${c.from}\``);
  }
  return out;
}

/**
 * The statements that alter a table. Every change egypay makes (a nullable or constant-default
 * column, a rename, an index) is one SQLite makes in place, so no engine rebuilds the table.
 */
export function alterSql(table: string, b: Blueprint): string[] {
  const d = b.dialect;
  const t = quote(d, table);
  const out: string[] = [];
  for (const c of b.commands) {
    switch (c.kind) {
      case 'column':
        if (c.column.autoIncrement || (!c.column.isNullable && c.column.defaultValue === undefined)) {
          throw new Error(`the column \`${c.column.name}\` can't be added in place`);
        }
        out.push(`alter table ${t} add ${d === 'mysql' ? '' : 'column '}${columnSql(d, c.column)}`);
        break;
      case 'rename':
        out.push(`alter table ${t} rename column ${quote(d, c.from)} to ${quote(d, c.to)}`);
        break;
      case 'index':
        out.push(indexSql(d, table, c));
        break;
    }
  }
  return out;
}
