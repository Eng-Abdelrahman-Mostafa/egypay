// The paymob driver's signature and status_map functions for the vector runner.
import { returnHmacString, transactionHmacString, transactionStatus } from '../../../src/drivers/paymob.js';
import { hmacSha512Hex } from '../../../src/signature/index.js';
import { registerFuncs, signed, stringMap } from '../vectors.js';

registerFuncs('signature.paymob', {
  transaction_hmac_string: (input) => signed(transactionHmacString(input.obj), input, hmacSha512Hex),
  return_hmac_string: (input) => signed(returnHmacString(stringMap(input, 'query')), input, hmacSha512Hex),
});

registerFuncs('status_map.paymob', {
  transaction_status: (input) => {
    const [status, raw] = transactionStatus(input.obj);
    return { status, raw };
  },
});
