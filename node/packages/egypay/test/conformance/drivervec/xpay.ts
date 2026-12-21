// The xpay driver's signature and status_map functions for the vector runner.
import { parseSignatureHeader, sessionStatus, signatureHeaderFor, signedPayload } from '../../../src/drivers/xpay.js';
import { bytes, registerFuncs, str } from '../vectors.js';

registerFuncs('signature.xpay', {
  signature_header: (input) => {
    const t = str(input, 'timestamp');
    if (!/^[+-]?\d+$/.test(t)) throw new Error('`timestamp` must be an integer');
    return { header: signatureHeaderFor(str(input, 'secret'), BigInt(t), bytes(input.body)) };
  },
  signed_payload: (input) => ({
    payload: signedPayload(str(input, 'timestamp'), bytes(input.body)).toString('utf8'),
  }),
  parse_signature_header: (input) => {
    const parsed = parseSignatureHeader(str(input, 'header'));
    if (parsed === undefined) return { parsed: null };
    return { parsed: { timestamp: parsed.timestamp, v1: parsed.signatures } };
  },
});

registerFuncs('status_map.xpay', {
  session_status: (input) => ({ status: sessionStatus(str(input, 'status'), str(input, 'payment_status')) }),
});
