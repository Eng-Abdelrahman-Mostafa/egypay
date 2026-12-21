// The geidea driver's signature and status_map functions for the vector runner.
import { callbackString, sessionSignature, statusOf } from '../../../src/drivers/geidea.js';
import { hmacSha256Base64 } from '../../../src/signature/index.js';
import { registerFuncs, signed, str } from '../vectors.js';

registerFuncs('signature.geidea', {
  session_signature: (input) => ({
    signature: sessionSignature(
      str(input, 'api_password'),
      str(input, 'public_key'),
      str(input, 'amount'),
      str(input, 'currency'),
      str(input, 'reference'),
      str(input, 'timestamp'),
    ),
  }),
  callback_string: (input) =>
    signed(callbackString(str(input, 'public_key'), input.order, str(input, 'timestamp')), input, hmacSha256Base64),
});

registerFuncs('status_map.geidea', {
  status_of: (input) => {
    const [status, raw] = statusOf(input.order);
    return { status, raw };
  },
});
