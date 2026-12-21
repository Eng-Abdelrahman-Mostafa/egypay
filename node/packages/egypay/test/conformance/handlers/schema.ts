/** db.schema: migrate a fresh database and read its catalogue. Engines not configured are skipped. */
import { snapshot } from '../../support/schema.js';
import { type Engine, server } from '../../support/testdb.js';
import { NotPorted, registerHandlers, str } from '../vectors.js';

registerHandlers({
  'db.schema': async (_ctx, c) => {
    const engine = str(c.input, 'engine') as Engine;
    if (server(engine) === undefined) throw new NotPorted(`${engine} is not configured in this run`);
    return snapshot(engine);
  },
});
