// The fawaterak driver's signature functions for the vector runner.
import { expiryHashString, paidHashString } from '../../../src/drivers/fawaterak.js';
import { hmacSha256Hex } from '../../../src/signature/index.js';
import { registerFuncs, signed, str } from '../vectors.js';

registerFuncs('signature.fawaterak', {
  paid_hash_string: (input) =>
    signed(
      paidHashString(str(input, 'invoice_id'), str(input, 'invoice_key'), str(input, 'payment_method')),
      input,
      hmacSha256Hex,
    ),
  expiry_hash_string: (input) =>
    signed(expiryHashString(str(input, 'reference_id'), str(input, 'payment_method')), input, hmacSha256Hex),
});
