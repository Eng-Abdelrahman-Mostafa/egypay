// The paytabs driver's signature and status_map functions for the vector runner.
import { returnString, statusOf } from '../../../src/drivers/paytabs.js';
import { hmacSha256Hex } from '../../../src/signature/index.js';
import { bytes, registerFuncs, signed, str, stringMap } from '../vectors.js';

registerFuncs('signature.paytabs', {
  return_string: (input) => signed(returnString(stringMap(input, 'fields')), input, hmacSha256Hex),
  ipn: (input) => ({ signature: hmacSha256Hex(str(input, 'key'), bytes(input.body)) }),
});

registerFuncs('status_map.paytabs', {
  status_of: (input) => ({ status: statusOf(str(input, 'response_status'), str(input, 'tran_type')) }),
});
