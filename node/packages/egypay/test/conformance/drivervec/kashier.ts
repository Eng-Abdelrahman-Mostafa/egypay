// The kashier driver's signature and status_map functions for the vector runner.
import {
  operationStatus,
  orderHash,
  statusOf,
  tokenizationHash,
  webhookSignatureString,
} from '../../../src/drivers/kashier.js';
import { hmacSha256Hex } from '../../../src/signature/index.js';
import { optStr, registerFuncs, signed, str } from '../vectors.js';

registerFuncs('signature.kashier', {
  order_hash: (input) => ({
    signature: orderHash(
      str(input, 'api_key'),
      str(input, 'merchant_id'),
      str(input, 'order'),
      str(input, 'amount'),
      str(input, 'currency'),
      optStr(input, 'customer_reference') ?? null,
    ),
  }),
  tokenization_hash: (input) => ({
    signature: tokenizationHash(str(input, 'api_key'), str(input, 'merchant_id'), str(input, 'customer_reference')),
  }),
  webhook_signature_string: (input) => signed(webhookSignatureString(input.data), input, hmacSha256Hex),
});

registerFuncs('status_map.kashier', {
  status_of: (input) => ({ status: statusOf(str(input, 'raw')) }),
  operation_status: (input) => ({ operation_status: operationStatus(input.body) }),
});
