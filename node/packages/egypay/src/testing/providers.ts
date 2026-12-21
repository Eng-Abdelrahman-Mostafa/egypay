/** Recorded provider fixtures, a transport that answers from them, and webhook signing for tests. */
import { readFileSync } from 'node:fs';
import { driverConfigKeys } from '../drivers/index.js';
import * as fake from '../drivers/fake.js';
import * as fawaterak from '../drivers/fawaterak.js';
import * as fawry from '../drivers/fawry.js';
import * as geidea from '../drivers/geidea.js';
import * as kashier from '../drivers/kashier.js';
import * as myfatoorah from '../drivers/myfatoorah.js';
import * as opay from '../drivers/opay.js';
import * as paymob from '../drivers/paymob.js';
import * as paysky from '../drivers/paysky.js';
import * as paytabs from '../drivers/paytabs.js';
import * as stripe from '../drivers/stripe.js';
import * as xpay from '../drivers/xpay.js';
import { DriverConfig, envName } from '../gateway/config.js';
import type { Ctx } from '../gateway/ctx.js';
import { errConfig, errInvalidRequest } from '../gateway/errors.js';
import { IncomingRequest } from '../gateway/gateway.js';
import { type OutgoingRequest, type Transport, TransportError, type TransportResponse } from '../gateway/http.js';
import { decodeJson, encodeJson, firstText, isObject, JsonNumber, pointer, toValue, valueText } from '../gateway/json.js';
import { hmacSha256Base64, hmacSha256Hex, hmacSha3512Hex, hmacSha512Hex, sha256Hex } from '../signature/index.js';

/**
 * Each recorded provider fixture and the URL pattern it answers in FakeProvider (`*` is any run of
 * characters); "" for fixtures answered by hand, such as webhook bodies. More specific patterns
 * come first: the first matching pattern answers.
 */
export const Fixtures: [string, string][] = [
  ['paymob/auth_tokens.json', '*/api/auth/tokens'],
  ['paymob/intention.json', '*/v1/intention/'],
  ['paymob/transaction_inquiry.json', '*/api/ecommerce/orders/transaction_inquiry'],
  ['paymob/orders.json', '*/api/ecommerce/orders'],
  ['paymob/payment_keys.json', '*/api/acceptance/payment_keys'],
  ['paymob/pay.json', '*/api/acceptance/payments/pay'],
  ['paymob/refund.json', '*/api/acceptance/void_refund/refund'],
  ['paymob/void.json', '*/api/acceptance/void_refund/void'],
  ['paymob/webhook_paid.json', ''],
  ['fawry/charge.json', '*/ECommerceWeb/Fawry/payments/charge'],
  ['fawry/status.json', '*/ECommerceWeb/Fawry/payments/status/v2*'],
  ['fawry/refund.json', '*/ECommerceWeb/Fawry/payments/refund'],
  ['fawry/cancel.json', '*/ECommerceWeb/api/orders/cancel-unpaid-order'],
  ['fawry/init.json', '*/fawrypay-api/api/payments/init'],
  ['fawry/webhook_paid.json', ''],
  ['kashier/session_payment.json', '*/v3/payment/sessions/*/payment'],
  ['kashier/session.json', '*/v3/payment/sessions'],
  ['kashier/refund.json', '*/v3/orders/*'],
  ['kashier/pay_with_token.json', '*/v3/orders'],
  ['kashier/transactions.json', '*/v2/aggregator/transactions*'],
  ['kashier/cards_customer.json', '*/v3/cards/customer*'],
  ['kashier/webhook_paid.json', ''],
  ['geidea/session.json', '*/payment-intent/api/v2/direct/session'],
  ['geidea/order.json', '*/pgw/api/v1/direct/order/*'],
  ['geidea/refund.json', '*/pgw/api/v2/direct/refund'],
  ['geidea/void.json', '*/pgw/api/v3/direct/void'],
  ['geidea/cancel.json', '*/pgw/api/v1/direct/cancel'],
  ['geidea/webhook_paid.json', ''],
  ['paysky/filter_transactions.json', '*/FilterTransactions*'],
  ['paysky/webhook_paid.json', ''],
  ['opay/create.json', '*/api/v1/international/cashier/create'],
  ['opay/status.json', '*/api/v1/international/cashier/status'],
  ['opay/refund.json', '*/api/v1/international/payment/refund/create'],
  ['opay/webhook_paid.json', ''],
  ['fawaterak/invoice_init_pay.json', '*/api/v2/invoiceInitPay'],
  ['fawaterak/invoice_data.json', '*/api/v2/getInvoiceData/*'],
  ['fawaterak/webhook_paid.json', ''],
  ['paytabs/request.json', '*/payment/request'],
  ['paytabs/query.json', '*/payment/query'],
  ['paytabs/follow_up.json', ''],
  ['paytabs/webhook_paid.json', ''],
  ['xpay/checkout_session_paid.json', '*/checkout/sessions/*'],
  ['xpay/checkout_session.json', '*/checkout/sessions'],
  ['xpay/refund.json', '*/refunds'],
  ['xpay/cancel.json', '*/payment-intents/*/cancel'],
  ['xpay/webhook_paid.json', ''],
  ['myfatoorah/payment.json', '*/v3/payments'],
  ['myfatoorah/invoice.json', '*/v3/invoices/*'],
  ['myfatoorah/refund.json', '*/v3/refunds'],
  ['myfatoorah/initiate_payment.json', '*/v2/InitiatePayment'],
  ['myfatoorah/refund_status.json', '*/v2/GetRefundStatus'],
  ['myfatoorah/webhook_paid.json', ''],
  ['myfatoorah/webhook_refund.json', ''],
  ['stripe/payment_intent_cancel.json', '*/v1/payment_intents/*/cancel'],
  ['stripe/payment_intent.json', '*/v1/payment_intents'],
  ['stripe/checkout_session_paid.json', '*/v1/checkout/sessions/*'],
  ['stripe/checkout_session.json', '*/v1/checkout/sessions'],
  ['stripe/refund.json', '*/v1/refunds'],
  ['stripe/webhook_paid.json', ''],
  ['stripe/webhook_dispute.json', ''],
  ['paypal/oauth_token.json', '*/v1/oauth2/token'],
  ['paypal/order_capture.json', '*/v2/checkout/orders/*/capture'],
  ['paypal/order.json', '*/v2/checkout/orders/*'],
  ['paypal/order_create.json', '*/v2/checkout/orders'],
  ['paypal/refund.json', '*/v2/payments/captures/*/refund'],
];

const fixtureRoot = new URL('../../fixtures/', import.meta.url);

/** A recorded fixture by path ("paymob/intention.json"), parsed (null when missing). */
export function fixture(path: string): unknown {
  try {
    return decodeJson(readFileSync(new URL(path, fixtureRoot)));
  } catch {
    return null;
  }
}

interface ProviderResponse {
  pattern: RegExp;
  status: number;
  body: Buffer;
}

function urlPattern(pattern: string): RegExp {
  const parts = pattern.split('*').map((p) => p.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
  return new RegExp('^' + parts.join('.*') + '$', 's');
}

/**
 * Answers provider requests from recorded fixtures; any other request fails. Use it as the
 * transport of the context the payments run with (`withTransport`).
 */
export class Provider implements Transport {
  private readonly responses: ProviderResponse[] = [];
  private readonly requests: OutgoingRequest[] = [];

  /** Answer requests whose URL matches pattern with body (status 200). */
  respond(pattern: string, body: Buffer | string): this {
    return this.respondStatus(pattern, 200, body);
  }

  /** Answer requests whose URL matches pattern with status and body. */
  respondStatus(pattern: string, status: number, body: Buffer | string): this {
    this.responses.push({ pattern: urlPattern(pattern), status, body: Buffer.from(body) });
    return this;
  }

  async send(_ctx: Ctx, r: OutgoingRequest): Promise<TransportResponse> {
    this.requests.push(r);
    for (const response of this.responses) {
      if (response.pattern.test(r.url)) return { status: response.status, body: response.body };
    }
    throw new TransportError('stray request to ' + r.url + ' (no fixture answers it)');
  }

  /** Every request sent, in order. */
  sent(): OutgoingRequest[] {
    return [...this.requests];
  }
}

/** A Provider answering driver's API with its recorded fixtures (paymob_legacy answers from the paymob fixtures). */
export function fakeProvider(driver: string): Provider {
  const folder = driver === 'paymob_legacy' ? 'paymob' : driver;
  const p = new Provider();
  for (const [path, pattern] of Fixtures) {
    if (pattern === '' || !path.startsWith(folder + '/')) continue;
    p.respond(pattern, encodeJson(fixture(path)));
  }
  return p;
}

/** A test config for a built-in driver with placeholder credentials. */
export function testConfig(driver: string): DriverConfig {
  const config = new DriverConfig(driver);
  const keys = driverConfigKeys(driver);
  for (const key of keys.secrets) {
    let value = 'test-' + key;
    if (driver === 'paysky') value = '74657374';
    else if (driver === 'fake' && key === 'secret') value = fake.testSecret;
    else if (driver === 'stripe' && key === 'secret_key') value = 'sk_test_egypay';
    else if (driver === 'stripe' && key === 'webhook_secret') value = 'whsec_test_secret';
    config.credential(key, value);
  }
  if (driver === 'paypal') config.option('webhook_id', '1JE4291016473214C');
  for (const key of keys.required) {
    if (config.get(key) !== undefined) continue;
    if (config.secretOrUndefined(key) !== undefined) continue;
    config.option(key, 'test-' + key);
  }
  return config;
}

/** The environment that configures driver like testConfig(driver) plus options. */
export function testEnv(driver: string, options: Record<string, string> | null = null): Record<string, string> {
  const config = testConfig(driver);
  const keys = driverConfigKeys(driver);
  const prefix = 'EGYPAY_' + envName(driver) + '_';
  const env: Record<string, string> = {};
  for (const key of [...keys.secrets, ...keys.options]) {
    const secret = config.secretOrUndefined(key);
    if (secret !== undefined) env[prefix + key.toUpperCase()] = secret;
    else {
      const value = config.get(key);
      if (value !== undefined) env[prefix + key.toUpperCase()] = value;
    }
  }
  for (const [key, value] of Object.entries(options ?? {})) env[prefix + key.toUpperCase()] = value;
  return env;
}

function jsonPost(payload: unknown): IncomingRequest {
  return IncomingRequest.post(encodeJson(payload)).withHeader('content-type', 'application/json');
}

function objectOf(payload: unknown): Record<string, unknown> | undefined {
  const value = toValue(payload);
  return isObject(value) ? (value as Record<string, unknown>) : undefined;
}

function nowSeconds(): bigint {
  return BigInt(Math.floor(Date.now() / 1000));
}

/**
 * Sign payload (the provider's own webhook body, see the * /webhook_paid.json fixtures) the way
 * the config's driver signs webhooks (every built-in driver but PayPal, which signs with its own
 * private key). XPay and Stripe webhooks are signed at the current time.
 */
export function signedWebhook(config: DriverConfig, payload: unknown): IncomingRequest {
  switch (config.driver) {
    case 'fake':
      return fake.webhook(config.secret('secret'), payload);
    case 'paymob':
    case 'paymob_legacy': {
      const obj = pointer(payload, '/obj');
      if (!obj.found) throw errInvalidRequest('a Paymob webhook needs `obj`');
      const hmac = hmacSha512Hex(config.secret('hmac_secret'), paymob.transactionHmacString(obj.value));
      return jsonPost(payload).withQuery('hmac', hmac);
    }
    case 'fawry': {
      const secret = config.secret('secure_key');
      const body = objectOf(payload);
      if (body === undefined) throw errInvalidRequest('a Fawry notification is an object');
      body.messageSignature = sha256Hex(fawry.notificationString(body) + secret);
      return jsonPost(body);
    }
    case 'kashier': {
      const data = pointer(payload, '/data');
      if (!data.found) throw errInvalidRequest('a Kashier webhook needs `data`');
      const sig = hmacSha256Hex(config.secret('api_key'), kashier.webhookSignatureString(data.value));
      return jsonPost(payload).withHeader(kashier.signatureHeader, sig);
    }
    default:
      return signedWebhookMore(config, payload);
  }
}

/** Sign the webhooks of the drivers signedWebhook does not sign itself. */
function signedWebhookMore(config: DriverConfig, payload: unknown): IncomingRequest {
  switch (config.driver) {
    case 'geidea': {
      const body = objectOf(payload);
      if (body === undefined || body.order === undefined || body.order === null) {
        throw errInvalidRequest('a Geidea callback needs `order`');
      }
      const timestamp = firstText(body, '/timeStamp', '/timestamp') ?? '';
      const publicKey = config.require('public_key');
      const key = config.secret('api_password');
      body.signature = hmacSha256Base64(key, geidea.callbackString(publicKey, body.order, timestamp));
      return jsonPost(body);
    }
    case 'paysky': {
      const object = objectOf(payload) ?? {};
      const fields: [string, string][] = [];
      for (const [key, value] of Object.entries(object)) {
        if (key !== 'SecureHash') fields.push([key, valueText(value)]);
      }
      return jsonPost(paysky.signedNotification(config.secret('secret_key'), fields));
    }
    case 'opay': {
      const body = objectOf(payload);
      if (body === undefined || body.payload === undefined || body.payload === null) {
        throw errInvalidRequest('an OPay callback needs `payload`');
      }
      body.sha512 = hmacSha3512Hex(config.secret('secret_key'), opay.callbackString(body.payload));
      return jsonPost(body);
    }
    case 'fawaterak': {
      const body = objectOf(payload) ?? {};
      const field = (key: string) => (key in body ? valueText(body[key]) : '');
      let message: string;
      if ('invoice_id' in body) {
        message = fawaterak.paidHashString(field('invoice_id'), field('invoice_key'), field('payment_method'));
      } else {
        const method = 'paymentMethod' in body ? field('paymentMethod') : field('payment_method');
        message = fawaterak.expiryHashString(field('referenceId'), method);
      }
      body.hashKey = hmacSha256Hex(config.secret('api_key'), message);
      return jsonPost(body);
    }
    case 'paytabs': {
      const key = config.secret('server_key');
      const body = Buffer.from(encodeJson(payload), 'utf8');
      return IncomingRequest.post(body)
        .withHeader('content-type', 'application/json')
        .withHeader(paytabs.signatureHeader, hmacSha256Hex(key, body));
    }
    case 'xpay': {
      // Signed now, so the driver's replay window accepts it.
      const key = config.secret('webhook_secret');
      const body = Buffer.from(encodeJson(payload), 'utf8');
      return IncomingRequest.post(body)
        .withHeader('content-type', 'application/json')
        .withHeader(xpay.signatureHeader, xpay.signatureHeaderFor(key, nowSeconds(), body));
    }
    case 'stripe': {
      // Signed now, so the driver's replay window accepts it.
      const key = config.secret('webhook_secret').split(',')[0]!.trim();
      const body = Buffer.from(encodeJson(payload), 'utf8');
      return IncomingRequest.post(body)
        .withHeader('content-type', 'application/json')
        .withHeader(stripe.signatureHeader, stripe.signatureHeaderValue(key, nowSeconds(), body));
    }
    case 'myfatoorah': {
      const codeValue = pointer(payload, '/Event/Code');
      let code: bigint | undefined;
      if (codeValue.found && codeValue.value instanceof JsonNumber && /^-?\d+$/.test(codeValue.value.text)) {
        code = BigInt(codeValue.value.text);
      }
      if (code === undefined) throw errInvalidRequest('a MyFatoorah webhook needs `Event.Code`');
      const data = pointer(payload, '/Data');
      if (!data.found) throw errInvalidRequest('a MyFatoorah webhook needs `Data`');
      const sig = myfatoorah.webhookSignature(config.secret('webhook_secret'), code, data.value);
      if (sig === undefined) throw errInvalidRequest(`no MyFatoorah event code ${code}`);
      return jsonPost(payload).withHeader(myfatoorah.signatureHeader, sig).withHeader(myfatoorah.versionHeader, 'v2');
    }
  }
  throw errConfig(`no webhook signing helper for driver \`${config.driver}\``);
}
