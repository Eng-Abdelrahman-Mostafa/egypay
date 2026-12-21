// The paypal driver's signature functions for the vector runner.
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { crc32Of, signedMessage, verifyTransmission } from '../../../src/drivers/paypal.js';
import { Code, DriverConfig, EgypayError, IncomingRequest, isObject, type Ctx, type KeyStore } from '../../../src/gateway/index.js';
import { REPO, bytes, registerHandlers, str, stringMap, type Case } from '../vectors.js';

/** Serves one certificate for any URL and records what was fetched. */
class RecordingKeys implements KeyStore {
  readonly fetched: string[] = [];

  constructor(private readonly certificate: Buffer) {}

  async fetch(_ctx: Ctx, _driver: string, url: string): Promise<Buffer> {
    this.fetched.push(url);
    return this.certificate;
  }
}

/** Names a verification outcome the way the signature suites do. */
function resultName(error: unknown): string {
  if (error === undefined) return 'verified';
  if (error instanceof EgypayError) {
    switch (error.code) {
      case Code.MissingSignature:
        return 'missing_signature';
      case Code.InvalidSignature:
        return 'invalid_signature';
      case Code.StaleCallback:
        return 'stale';
    }
  }
  return 'unexpected error: ' + (error instanceof Error ? error.message : String(error));
}

const expects = (c: Case, key: string) => isObject(c.expected) && Object.prototype.hasOwnProperty.call(c.expected, key);

registerHandlers({
  // Verifies a delivery's transmission: {result, fetched, message?}.
  'signature.paypal': async (ctx: Ctx, c: Case) => {
    const input = c.input;
    const keys = new RecordingKeys(readFileSync(join(REPO, str(input, 'certificate'))));
    const webhookId = str(input, 'webhook_id');
    const config = new DriverConfig('paypal').option('webhook_id', webhookId);
    if (input.mode === 'live') config.mode = 'live';
    if (input.accept_simulator === true) config.option('accept_simulator', 'true');
    const body = bytes(input.body_base64);
    const request = IncomingRequest.post(body);
    const headers = stringMap(input, 'headers');
    for (const [name, value] of Object.entries(headers)) request.withHeader(name, value);
    const now = Number(BigInt(str(input, 'now')));
    let error: unknown;
    try {
      await verifyTransmission(ctx, config, request, keys, now);
    } catch (e) {
      error = e;
    }
    const out: Record<string, unknown> = { result: resultName(error), fetched: keys.fetched.length > 0 };
    if (expects(c, 'message')) {
      out.message = signedMessage(
        headers['paypal-transmission-id'] ?? '',
        headers['paypal-transmission-time'] ?? '',
        webhookId,
        body,
      );
    }
    return out;
  },
  // The CRC-32 of a body: {crc32}.
  'signature.paypal_crc32': (_ctx: Ctx, c: Case) => ({ crc32: String(crc32Of(bytes(c.input.body))) }),
});
