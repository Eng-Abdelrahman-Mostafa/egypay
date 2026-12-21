/**
 * egypay's Ace commands (`commands: [() => import('@eng-abdelrahman-mostafa/egypay-adonis/commands')]` in adonisrc.ts):
 * one Ace command per egypay console command (egypay:drivers, egypay:reconcile,
 * egypay:webhooks:retry, egypay:outbox and any the core registers later), with the same flags,
 * plus egypay:migrate.
 */
import { BaseCommand } from '@adonisjs/core/ace';
import type { CommandMetaData } from '@adonisjs/core/types/ace';
import {
  type Command,
  type Console,
  Egypay,
  type FlagSpec,
  type Flags,
  background,
  commands,
  defaultConfig,
  errInvalidRequest,
  migrations,
} from '@eng-abdelrahman-mostafa/egypay';
import '../types.js';

type AceCommand = typeof BaseCommand;

/** The Ace property name of a flag (older-than → olderThan). */
function property(flag: string): string {
  return flag.replace(/-([a-z0-9])/g, (_m, c: string) => c.toUpperCase());
}

/** egypay's console output on an Ace command's logger. */
class AceConsole implements Console {
  constructor(readonly command: BaseCommand) {}
  line(text: string): void {
    this.command.logger.log(text);
  }
  info(text: string): void {
    this.command.logger.info(text);
  }
  warn(text: string): void {
    this.command.logger.warning(text);
  }
  error(text: string): void {
    this.command.logger.error(text);
  }
  table(headers: string[], rows: string[][]): void {
    const table = this.command.ui.table();
    table.head(headers);
    for (const row of rows) table.row(row);
    table.render();
  }
}

/** The flags egypay's command takes, read from the Ace command's parsed flags. */
function flagsOf(instance: BaseCommand, specs: FlagSpec[]): Flags {
  const flags: Flags = new Map();
  const values = instance as unknown as Record<string, unknown>;
  for (const spec of specs) {
    const value = values[property(spec.name)];
    switch (spec.kind) {
      case 'bool':
        flags.set(spec.name, value === true);
        break;
      case 'list':
        flags.set(spec.name, Array.isArray(value) ? value.map(String) : []);
        break;
      case 'string':
        flags.set(spec.name, value === undefined ? (spec.default ?? '') : String(value));
        break;
      default: {
        if (value === undefined) {
          flags.set(spec.name, spec.default ?? 0);
          break;
        }
        const n = Number(value);
        if (!Number.isInteger(n) || (spec.kind === 'uint' && n < 0)) {
          throw errInvalidRequest(`invalid value "${String(value)}" for flag --${spec.name}`);
        }
        flags.set(spec.name, n);
      }
    }
  }
  return flags;
}

/** An Ace command running egypay's command named like core. */
function aceCommand(core: Command): AceCommand {
  const name = core.name();
  const specs = core.flags();
  class EgypayCommand extends BaseCommand {
    static override commandName = name;
    static override description = core.description();
    static override options = { startApp: true };

    override async run(): Promise<void> {
      const e = await this.app.container.make('egypay');
      const command = e.commands().find((c) => c.name() === name);
      if (command === undefined) throw errInvalidRequest(`no command \`${name}\``);
      this.exitCode = await command.run(e.bind(background), flagsOf(this, specs), new AceConsole(this));
    }
  }
  for (const spec of specs) {
    const type = spec.kind === 'bool' ? 'boolean' : spec.kind === 'list' ? 'array' : spec.kind === 'string' ? 'string' : 'number';
    EgypayCommand.defineFlag(property(spec.name), {
      type,
      flagName: spec.name,
      description: spec.kind === 'list' ? `--${spec.name} (repeatable)` : `--${spec.name}`,
      ...(spec.default !== undefined ? { default: spec.default } : {}),
    });
  }
  return EgypayCommand;
}

/** egypay:migrate runs egypay's migrations on its database. */
class MigrateCommand extends BaseCommand {
  static override commandName = 'egypay:migrate';
  static override description = "Run egypay's migrations on its database";
  static override options = { startApp: true };

  override async run(): Promise<void> {
    const e = await this.app.container.make('egypay');
    const db = e.database();
    if (db === null) {
      this.logger.error('egypay has no database (set `database` in config/egypay.ts)');
      this.exitCode = 1;
      return;
    }
    const ran = await migrations.migrate(db.knex, migrations.allMigrations());
    this.logger.info(`${ran} egypay migration(s) ran`);
    this.exitCode = 0;
  }
}

let list: AceCommand[] | null = null;

function all(): AceCommand[] {
  // The names and flags don't depend on the configuration: a bare manager lists them.
  list ??= [...commands(new Egypay(defaultConfig())).map(aceCommand), MigrateCommand];
  return list;
}

/** The commands' metadata (the Ace loader contract). */
export async function getMetaData(): Promise<CommandMetaData[]> {
  return all().map((c) => c.serialize());
}

/** The command named in metaData (the Ace loader contract). */
export async function getCommand(metaData: CommandMetaData): Promise<AceCommand | null> {
  return all().find((c) => c.commandName === metaData.commandName) ?? null;
}
