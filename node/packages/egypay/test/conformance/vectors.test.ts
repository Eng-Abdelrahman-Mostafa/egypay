import { describe, it, afterAll, expect } from 'vitest';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { background } from '../../src/index.js';
import './handlers/index.js';
import { fail, fragmentFor, operations, pass } from './report.js';
import { NotPorted, SPEC, allHandlers, loadSuites, runCase } from './vectors.js';

fragmentFor('vectors');
const suites = loadSuites();
const handlers = allHandlers();
const used = new Set<string>();
let complete = true;

for (const suite of suites) {
  describe(suite.name, () => {
    for (const c of suite.cases) {
      used.add(c.operation);
      if (!handlers.has(c.operation)) {
        complete = false;
        it.skip(c.id, () => {});
        continue;
      }
      it(c.id, async (context) => {
        let message: string;
        try {
          message = await runCase(background, c);
        } catch (error) {
          if (error instanceof NotPorted) {
            complete = false;
            context.skip(error.message);
            return;
          }
          message = `threw: ${(error as Error)?.stack ?? String(error)}`;
        }
        if (message !== '') {
          fail(c.id, message);
          expect.fail(message);
        }
        pass(c.id);
      });
    }
  });
}

afterAll(() => {
  if (complete && [...used].every((op) => handlers.has(op))) operations([...handlers.keys()]);
});

export const specVersion = readFileSync(join(SPEC, 'SPEC_VERSION'), 'utf8').trim();
