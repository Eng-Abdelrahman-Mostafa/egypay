// The paysky driver's signature and status_map functions for the vector runner.
import { secureHash } from '../../../src/drivers/paysky.js';
import { registerFuncs, str, stringMap } from '../vectors.js';

registerFuncs('signature.paysky', {
  secure_hash: (input) => ({ signature: secureHash(str(input, 'secret_hex'), stringMap(input, 'fields')) }),
});
