/** egypay's console commands in a Nest application context. */
import type { INestApplicationContext } from '@nestjs/common';
import { EgypayError } from '@eng-abdelrahman-mostafa/egypay';
import { EgypayService } from './service.js';

/** Where a command run writes. */
export interface CommandOutput {
  write(text: string): unknown;
}

/** The command that runs egypay's migrations on the module's database. */
export const MIGRATE_COMMAND = 'egypay:migrate';

/**
 * Run the egypay command argv names (`['egypay:reconcile', '--older-than', '30']`) with the
 * application's egypay; the exit code. `egypay:migrate` runs the migrations; no command (or
 * `list`) lists the commands.
 */
export async function runEgypayCommand(
  app: INestApplicationContext,
  argv: readonly string[],
  out: CommandOutput = process.stdout,
  err: CommandOutput = process.stderr,
): Promise<number> {
  const service = app.get(EgypayService, { strict: false });
  const name = argv[0] ?? 'list';
  try {
    if (name === 'list' || name === '--help' || name === '-h') {
      const rows: Array<[string, string]> = [
        ...service.egypay.commands().map((c): [string, string] => [c.name(), c.description()]),
        [MIGRATE_COMMAND, "Run egypay's database migrations"],
      ];
      const width = Math.max(...rows.map(([n]) => n.length));
      for (const [n, description] of rows) out.write(`${n.padEnd(width)}  ${description}\n`);
      return 0;
    }
    if (name === MIGRATE_COMMAND) {
      const ran = await service.migrate();
      out.write(`${ran} migration${ran === 1 ? '' : 's'} ran\n`);
      return 0;
    }
    const result = await service.command(argv.join(' '));
    out.write(result.output);
    return result.exitCode;
  } catch (error) {
    err.write((error instanceof EgypayError || error instanceof Error ? error.message : String(error)) + '\n');
    return 2;
  }
}
