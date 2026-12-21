/**
 * egypay's console commands: egypay:drivers, egypay:reconcile, egypay:webhooks:retry,
 * egypay:outbox and the routing commands (routing-admin.ts). The scoped ones take --tenant ID
 * (repeatable), --central and --all-tenants.
 */
import { configDriverNames } from './config.js';
import { type Ctx, background } from './gateway/ctx.js';
import { errConfig, errFramework, errInvalidRequest } from './gateway/errors.js';
import { missingKeys } from './gateway/config.js';
import { CENTRAL_OWNER } from './gateway/scope.js';
import type { Egypay } from './manager.js';
import type { Payments } from './payments.js';
import { ScopeCentral, currentOwner, tenantScope, withTenant } from './scope.js';

/** Where a command writes. */
export interface Console {
  line(text: string): void;
  info(text: string): void;
  warn(text: string): void;
  error(text: string): void;
  table(headers: string[], rows: string[][]): void;
}

/** A console that collects what is written as lines of text. */
export class BufferConsole implements Console {
  readonly lines: string[] = [];

  line(text: string): void {
    this.lines.push(text);
  }
  info(text: string): void {
    this.lines.push(text);
  }
  warn(text: string): void {
    this.lines.push(text);
  }
  error(text: string): void {
    this.lines.push(text);
  }
  table(headers: string[], rows: string[][]): void {
    this.lines.push(headers.join(' | '));
    for (const row of rows) this.lines.push(row.join(' | '));
  }

  /** Everything written, one line each. */
  output(): string {
    return this.lines.map((l) => l + '\n').join('');
  }
}

/** A flag definition: a value flag takes the next argument (or `--name=value`). */
export interface FlagSpec {
  name: string;
  kind: 'bool' | 'uint' | 'int' | 'list' | 'string';
  default?: number | string;
}

/** Parsed flags. */
export type Flags = Map<string, number | boolean | string | string[]>;

/** A console command. */
export interface Command {
  name(): string;
  description(): string;
  /** The flags the command takes. */
  flags(): FlagSpec[];
  /** Run it; the exit code (0: success). */
  run(ctx: Ctx, flags: Flags, out: Console): Promise<number>;
}

/** Parse args against specs (Go flag syntax: -name or --name, value as next arg or after =). */
export function parseFlags(specs: FlagSpec[], args: string[]): Flags {
  const flags: Flags = new Map();
  for (const spec of specs) {
    if (spec.kind === 'bool') flags.set(spec.name, false);
    else if (spec.kind === 'list') flags.set(spec.name, []);
    else if (spec.kind === 'string') flags.set(spec.name, spec.default ?? '');
    else flags.set(spec.name, spec.default ?? 0);
  }
  for (let i = 0; i < args.length; i++) {
    const arg = args[i]!;
    if (!arg.startsWith('-') || arg === '-' || arg === '--') throw errInvalidRequest(`unexpected argument \`${arg}\``);
    let name = arg.replace(/^--?/, '');
    let value: string | undefined;
    const eq = name.indexOf('=');
    if (eq >= 0) {
      value = name.slice(eq + 1);
      name = name.slice(0, eq);
    }
    const spec = specs.find((s) => s.name === name);
    if (spec === undefined) throw errInvalidRequest(`flag provided but not defined: -${name}`);
    if (spec.kind === 'bool') {
      flags.set(name, value === undefined ? true : ['1', 't', 'true', 'T', 'TRUE', 'True'].includes(value));
      continue;
    }
    if (value === undefined) {
      if (i + 1 >= args.length) throw errInvalidRequest(`flag needs an argument: -${name}`);
      value = args[++i]!;
    }
    if (spec.kind === 'list') {
      (flags.get(name) as string[]).push(value);
    } else if (spec.kind === 'string') {
      flags.set(name, value);
    } else {
      const ok = spec.kind === 'uint' ? /^\d+$/.test(value) : /^-?\d+$/.test(value);
      if (!ok) throw errInvalidRequest(`invalid value "${value}" for flag -${name}`);
      flags.set(name, Number(value));
    }
  }
  return flags;
}

/** The --tenant (repeatable), --all-tenants and --central flags of a scoped command. */
export const scopeFlags: FlagSpec[] = [
  { name: 'tenant', kind: 'list' },
  { name: 'all-tenants', kind: 'bool' },
  { name: 'central', kind: 'bool' },
];

/** The owner keys a scoped command runs for ('' is the central application). */
export async function scopeKeys(e: Egypay, ctx: Ctx, flags: Flags): Promise<string[]> {
  if (flags.get('all-tenants') === true) {
    const tenants = e.tenancy();
    if (tenants === null) throw errConfig('--all-tenants needs tenancy');
    let keys: string[];
    try {
      keys = [...(await tenants.tenants(ctx))];
    } catch (error) {
      throw errFramework(error instanceof Error ? error.message : String(error), error);
    }
    keys.sort();
    return [...keys, ''];
  }
  const tenants = (flags.get('tenant') as string[] | undefined) ?? [];
  if (tenants.length === 0) return [''];
  const keys = [...tenants];
  if (flags.get('central') === true) keys.push('');
  return keys;
}

/** @internal "central" or "tenant <key>". */
export function scopeLabel(key: string): string {
  return key === '' ? 'central' : 'tenant ' + key;
}

/** @internal The context and payment service of one owner (Go's Egypay.in). */
export function inOwner(e: Egypay, ctx: Ctx, key: string): [Ctx, Payments] {
  return [withTenant(ctx, key), e.payments().scope(key === CENTRAL_OWNER ? ScopeCentral : tenantScope(key))];
}

/** Minutes as milliseconds, at most 100 years. */
function clampMinutes(minutes: number): number {
  return Math.min(minutes, 52_560_000) * 60_000;
}

const messageOf = (error: unknown) => (error instanceof Error ? error.message : String(error));

/** egypay:drivers lists the payment gateways, their configuration and capabilities. */
class DriversCommand implements Command {
  constructor(readonly e: Egypay) {}
  name() {
    return 'egypay:drivers';
  }
  description() {
    return 'List the payment gateways, their configuration and capabilities';
  }
  flags(): FlagSpec[] {
    return [];
  }
  async run(ctx: Ctx, _flags: Flags, out: Console): Promise<number> {
    const e = this.e;
    const names = configDriverNames(e.config());
    for (const name of e.names()) if (!names.includes(name)) names.push(name);
    names.sort();
    const owner = currentOwner(ctx);
    const rows: string[][] = [];
    for (const name of names) {
      let driver;
      try {
        driver = await e.driverFor(owner, name, ctx);
      } catch {
        continue;
      }
      const caps = driver.capabilities();
      const missing = missingKeys(driver.gateway().configKeys(), driver.config());
      let configured = missing.length > 0 ? 'no (missing ' + missing.join(', ') + ')' : 'yes';
      if (!driver.config().isEnabled()) configured += ', disabled';
      const proof = caps.signature_covers_outcome ? 'signature' : 'inquiry';
      rows.push([name, driver.config().driver, driver.config().mode, configured, caps.operations.join(', '), caps.methods.join(', '), proof]);
    }
    out.table(['Name', 'Driver', 'Mode', 'Configured', 'Operations', 'Methods', 'Webhook proof'], rows);
    out.info('default driver: ' + e.config().default);
    return 0;
  }
}

/** egypay:reconcile inquires open payments the provider never confirmed. */
class ReconcileCommand implements Command {
  constructor(readonly e: Egypay) {}
  name() {
    return 'egypay:reconcile';
  }
  description() {
    return 'Inquire open payments the provider never confirmed';
  }
  flags(): FlagSpec[] {
    return [{ name: 'older-than', kind: 'uint', default: 0 }, { name: 'limit', kind: 'int', default: 500 }, ...scopeFlags];
  }
  async run(ctx: Ctx, flags: Flags, out: Console): Promise<number> {
    const keys = await scopeKeys(this.e, ctx, flags);
    let minutes = flags.get('older-than') as number;
    if (minutes === 0) minutes = this.e.config().reconcileAfter;
    let failures = 0;
    for (const key of keys) {
      const [octx, payments] = inOwner(this.e, ctx, key);
      let report;
      try {
        report = await payments.reconcile(clampMinutes(minutes), flags.get('limit') as number, octx);
      } catch (error) {
        out.error(`${scopeLabel(key)}: ${messageOf(error)}`);
        failures++;
        continue;
      }
      out.line(`${scopeLabel(key)}: ${report.checked} checked, ${report.changed} changed, ${report.failed.length} failed`);
      for (const f of report.failed) out.warn(f.reference + ': ' + f.error);
      failures += report.failed.length;
    }
    return failures > 0 ? 1 : 0;
  }
}

/** egypay:webhooks:retry processes again the stored webhooks whose processing failed. */
class RetryWebhooksCommand implements Command {
  constructor(readonly e: Egypay) {}
  name() {
    return 'egypay:webhooks:retry';
  }
  description() {
    return 'Process again the stored webhooks whose processing failed';
  }
  flags(): FlagSpec[] {
    return [
      { name: 'older-than', kind: 'uint', default: 1 },
      { name: 'limit', kind: 'int', default: 500 },
      { name: 'max-attempts', kind: 'int', default: 20 },
      ...scopeFlags,
    ];
  }
  async run(ctx: Ctx, flags: Flags, out: Console): Promise<number> {
    const keys = await scopeKeys(this.e, ctx, flags);
    let failures = 0;
    for (const key of keys) {
      const [octx, payments] = inOwner(this.e, ctx, key);
      let result;
      try {
        result = await payments.retryWebhooks(
          clampMinutes(flags.get('older-than') as number),
          flags.get('limit') as number,
          flags.get('max-attempts') as number,
          octx,
        );
      } catch (error) {
        out.error(`${scopeLabel(key)}: ${messageOf(error)}`);
        failures++;
        continue;
      }
      out.line(`${scopeLabel(key)}: ${result.tried} retried, ${result.succeeded} processed`);
      failures += result.tried - result.succeeded;
    }
    return failures > 0 ? 1 : 0;
  }
}

/** egypay:outbox delivers the payment events whose delivery failed. */
class DeliverOutboxCommand implements Command {
  constructor(readonly e: Egypay) {}
  name() {
    return 'egypay:outbox';
  }
  description() {
    return 'Deliver the payment events whose delivery failed';
  }
  flags(): FlagSpec[] {
    return [{ name: 'older-than', kind: 'uint', default: 1 }, { name: 'limit', kind: 'int', default: 500 }, ...scopeFlags];
  }
  async run(ctx: Ctx, flags: Flags, out: Console): Promise<number> {
    const keys = await scopeKeys(this.e, ctx, flags);
    let failures = 0;
    for (const key of keys) {
      const [octx, payments] = inOwner(this.e, ctx, key);
      let result;
      try {
        result = await payments.deliverOutbox(clampMinutes(flags.get('older-than') as number), flags.get('limit') as number, octx);
      } catch (error) {
        out.error(`${scopeLabel(key)}: ${messageOf(error)}`);
        failures++;
        continue;
      }
      out.line(`${scopeLabel(key)}: ${result.tried} pending, ${result.delivered} delivered`);
      failures += result.tried - result.delivered;
    }
    return failures > 0 ? 1 : 0;
  }
}

const extraCommands: Array<(e: Egypay) => Command> = [];

/** @internal Add a command to every manager's list (the routing commands). */
export function registerCommand(make: (e: Egypay) => Command): void {
  extraCommands.push(make);
}

/** egypay's console commands for e. */
export function commands(e: Egypay): Command[] {
  return [new DriversCommand(e), new ReconcileCommand(e), new RetryWebhooksCommand(e), new DeliverOutboxCommand(e), ...extraCommands.map((m) => m(e))];
}

/** The outcome of a command run. */
export interface CommandResult {
  output: string;
  exitCode: number;
}

/**
 * Run the command a line names ("egypay:reconcile --older-than 1") among e's commands with ctx;
 * an error a command throws propagates.
 */
export async function runCommand(e: Egypay, line: string, ctx: Ctx = background): Promise<CommandResult> {
  const fields = line.trim().split(/\s+/).filter((f) => f !== '');
  if (fields.length === 0) throw errInvalidRequest('no command');
  const command = commands(e).find((c) => c.name() === fields[0]);
  if (command === undefined) throw errInvalidRequest(`no command \`${fields[0]}\``);
  const flags = parseFlags(command.flags(), fields.slice(1));
  const out = new BufferConsole();
  const exitCode = await command.run(e.bind(ctx), flags, out);
  return { output: out.output(), exitCode };
}
