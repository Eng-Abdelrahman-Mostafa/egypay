/** The `gateway.*` operations: drivers against canned provider answers. */
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { lookupDriver } from '../../../src/drivers/index.js';
import {
  DriverConfig,
  IncomingRequest,
  StaticKeyStore,
  newCardToken,
  parseCheckoutRequest,
  toValue,
  verifyWebhook,
  withTime,
  withTransport,
  withoutRetryWaits,
  isObject,
  type CardToken,
  type Ctx,
  type Gateway,
  type JsonObject,
  type PaymentRef,
  type RefundRequest,
} from '../../../src/index.js';
import { FakeTransport, sentJson } from '../fake.js';
import { NotPorted, SPEC, bytes, money, obj, optStr, registerHandlers, resultJson, str, type Case } from '../vectors.js';

export const gatewayOperations = [
  'gateway.capabilities', 'gateway.checkout', 'gateway.inquire', 'gateway.refund', 'gateway.void',
  'gateway.capture', 'gateway.cancel', 'gateway.complete', 'gateway.charge_saved',
  'gateway.provider_methods', 'gateway.parse_webhook', 'gateway.verify_webhook',
  'gateway.claims_webhook', 'gateway.verify_return',
];

/** A driver config from its vector form. */
export function configFromVector(value: JsonObject): DriverConfig {
  const driver = str(value, 'driver');
  const config = new DriverConfig(driver, optStr(value, 'name') ?? driver);
  if (value.mode === 'live') config.mode = 'live';
  for (const [k, v] of Object.entries(obj(value, 'credentials'))) config.credential(k, String(v));
  for (const [k, v] of Object.entries(obj(value, 'options'))) config.option(k, String(v));
  return config;
}

/** An incoming request from its vector form. */
export function incoming(value: JsonObject): IncomingRequest {
  const body = value.body !== undefined && value.body !== null ? bytes(value.body) : Buffer.alloc(0);
  const r = IncomingRequest.post(body);
  if (typeof value.method === 'string') r.method = value.method;
  for (const [k, v] of Object.entries(obj(value, 'headers'))) r.withHeader(k, String(v));
  if (Array.isArray(value.query)) {
    for (const p of value.query) {
      const pair = p as string[];
      r.withQuery(String(pair[0]), String(pair[1]));
    }
  }
  return r;
}

/** A payment reference from its vector form. */
export function paymentFromVector(value: unknown): PaymentRef {
  const v = isObject(value) ? value : {};
  const s = (k: string) => (typeof v[k] === 'string' ? (v[k] as string) : null);
  return {
    reference: s('reference') ?? '',
    provider_reference: s('provider_reference'),
    transaction_id: s('transaction_id'),
    amount: money(v.amount),
    save_card_for: s('save_card_for'),
  };
}

export function refundFromVector(value: unknown): RefundRequest {
  const v = isObject(value) ? value : {};
  return {
    amount: money(v.amount),
    reason: typeof v.reason === 'string' ? v.reason : null,
    refund_reference: typeof v.refund_reference === 'string' ? v.refund_reference : '',
  };
}

export function cardFromVector(value: unknown): CardToken {
  const v = isObject(value) ? value : {};
  const s = (k: string) => (typeof v[k] === 'string' ? (v[k] as string) : null);
  const n = (k: string) => (v[k] === null || v[k] === undefined ? null : Number(String(v[k])));
  return newCardToken(s('token') ?? '', {
    last_four: s('last_four'),
    brand: s('brand'),
    expiry_month: n('expiry_month'),
    expiry_year: n('expiry_year'),
    provider_customer: s('provider_customer'),
    kind: s('kind') ?? 'card',
  });
}

export function capabilitiesJson(g: Gateway): JsonObject {
  const keys = g.configKeys();
  const caps = toValue(g.capabilities()) as JsonObject;
  const cur = caps.currencies;
  if (isObject(cur)) {
    for (const key of ['minimums', 'granularity']) {
      const m = cur[key];
      if (isObject(m)) for (const k of Object.keys(m)) m[k] = String(m[k]);
    }
  }
  const ack = g.webhookAck();
  return {
    name: g.name(),
    config_keys: { secrets: keys.secrets ?? [], options: keys.options ?? [], required: keys.required ?? [] },
    capabilities: caps,
    webhook_tolerance: g.webhookTolerance().toString(),
    webhook_ack: { status: String(ack.status), content_type: ack.contentType, body: ack.body },
  };
}

async function execute(ctx: Ctx, op: string, input: JsonObject): Promise<unknown> {
  const names: string[] = [];
  if (typeof input.driver === 'string') names.push(input.driver);
  if (isObject(input.config) && typeof input.config.driver === 'string') names.push(input.config.driver);
  if (Array.isArray(input.drivers)) for (const d of input.drivers) names.push(String(d));
  for (const name of names) if (!lookupDriver(name)) throw new NotPorted(`driver ${name} is not ported yet`);
  const find = (name: string): Gateway => lookupDriver(name)!;

  if (op === 'gateway.capabilities') return capabilitiesJson(find(str(input, 'driver')));
  if (op === 'gateway.claims_webhook') {
    const request = incoming(obj(input, 'request'));
    return { claimed_by: (input.drivers as string[]).filter((d) => find(d).claimsWebhook(request)) };
  }
  if (typeof input.now === 'string') ctx = withTime(ctx, new Date(input.now));
  const config = configFromVector(obj(input, 'config'));
  const g = find(config.driver);
  switch (op) {
    case 'gateway.parse_webhook':
      return resultJson(g.parseWebhook(ctx, config, incoming(obj(input, 'request'))));
    case 'gateway.verify_webhook': {
      const keys = new StaticKeyStore();
      for (const [url, path] of Object.entries(obj(input, 'certificates'))) {
        keys.set(url, readFileSync(join(SPEC, 'fixtures', String(path))));
      }
      return resultJson(verifyWebhook(ctx, g, config, incoming(obj(input, 'request')), keys));
    }
    case 'gateway.verify_return':
      return resultJson(g.verifyReturn(ctx, config, incoming(obj(input, 'request'))));
  }
  const fake = FakeTransport.fromVector(input.responses);
  ctx = withoutRetryWaits(withTransport(ctx, fake));
  const payment = () => paymentFromVector(input.payment);
  let out: JsonObject;
  switch (op) {
    case 'gateway.checkout':
      out = await resultJson(g.checkout(ctx, config, parseCheckoutRequest(input.request)));
      break;
    case 'gateway.inquire':
      out = await resultJson(g.inquire(ctx, config, payment()));
      break;
    case 'gateway.refund':
      out = await resultJson(g.refund(ctx, config, payment(), refundFromVector(input.refund)));
      break;
    case 'gateway.void':
      out = await resultJson(g.void(ctx, config, payment()));
      break;
    case 'gateway.capture':
      out = await resultJson(g.capture(ctx, config, payment(), money(input.amount)));
      break;
    case 'gateway.cancel':
      out = await resultJson(g.cancel(ctx, config, payment()));
      break;
    case 'gateway.complete':
      out = await resultJson(g.complete(ctx, config, payment()));
      break;
    case 'gateway.charge_saved':
      out = await resultJson(g.chargeSaved(ctx, config, parseCheckoutRequest(input.request), cardFromVector(input.card)));
      break;
    case 'gateway.provider_methods':
      out = await resultJson(g.providerMethods(ctx, config, money(input.amount)));
      break;
    default:
      throw new Error('unknown operation ' + op);
  }
  out.requests = fake.sent.map(sentJson).filter((j) => !String(j.url).endsWith('/v1/oauth2/token'));
  return out;
}

registerHandlers(
  Object.fromEntries(gatewayOperations.map((op) => [op, (ctx: Ctx, c: Case) => execute(ctx, op, c.input)])),
);
