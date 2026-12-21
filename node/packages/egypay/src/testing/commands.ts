/** Running egypay's console commands in tests. */
import { type CommandResult, runCommand as run } from '../commands.js';
import type { Ctx } from '../gateway/ctx.js';
import type { Egypay } from '../manager.js';
import type { Harness } from './egypaytest.js';

/**
 * Run one of egypay's console commands ("egypay:reconcile --older-than 1") with the harness's
 * context (its clock and database): what it printed and its exit code.
 */
export function command(h: Harness, line: string): Promise<CommandResult> {
  return run(h.egypay, line, h.dbContext());
}

/** Run the command line names among e's commands with ctx. */
export function runCommand(e: Egypay, line: string, ctx: Ctx): Promise<CommandResult> {
  return run(e, line, ctx);
}
