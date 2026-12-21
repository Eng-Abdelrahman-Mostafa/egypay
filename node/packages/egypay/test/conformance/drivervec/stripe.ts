// The stripe driver's signature function for the vector runner.
import { verifySignature } from '../../../src/drivers/stripe.js';
import { EgypayError, isObject, type Json, type JsonObject } from '../../../src/gateway/index.js';
import { bytes, registerHandlers, str, type Case } from '../vectors.js';

/** A verification outcome named the way the signature suites do. */
function verificationResult(error: unknown): string {
  if (error === undefined) return 'verified';
  if (error instanceof EgypayError) {
    switch (error.code) {
      case 'missing_signature':
        return 'missing_signature';
      case 'invalid_signature':
        return 'invalid_signature';
      case 'stale_callback':
        return 'stale';
    }
  }
  return 'unexpected error: ' + (error as Error).message;
}

const expects = (expected: Json, key: string) => isObject(expected) && Object.prototype.hasOwnProperty.call(expected, key);

/** Verify a Stripe-Signature header: {result, signed_at?}. */
function stripeSignature(c: Case): JsonObject {
  const input = c.input;
  const secrets = (input.secrets as Json[]).map((s) => s as string);
  const header = typeof input.header === 'string' ? input.header : null;
  const now = BigInt(str(input, 'now'));
  const tolerance = BigInt(str(input, 'tolerance'));
  let signedAt = 0n;
  let error: unknown;
  try {
    signedAt = verifySignature('stripe', header, bytes(input.payload_base64), secrets, now, tolerance);
  } catch (e) {
    error = e;
  }
  const out: JsonObject = { result: verificationResult(error) };
  if (error === undefined && expects(c.expected, 'signed_at')) out.signed_at = signedAt.toString();
  return out;
}

registerHandlers({ 'signature.stripe': (_ctx, c) => stripeSignature(c) });
