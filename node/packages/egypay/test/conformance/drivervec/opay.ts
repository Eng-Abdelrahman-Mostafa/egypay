// The opay driver's signature and status_map functions for the vector runner.
import { callbackString, sortedJson, statusOf } from '../../../src/drivers/opay.js';
import { hmacSha3512Hex } from '../../../src/signature/index.js';
import { registerFuncs, signed, str } from '../vectors.js';

registerFuncs('signature.opay', {
  callback_string: (input) => signed(callbackString(input.payload), input, hmacSha3512Hex),
  sorted: (input) => ({ json: sortedJson(input.value) }),
});

registerFuncs('status_map.opay', {
  status_of: (input) => ({ status: statusOf(str(input, 'raw')) }),
});
