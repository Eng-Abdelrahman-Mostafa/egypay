/** Webhooks: verified, stored once (payment_webhook_receipts), then applied or queued. */
import { PaymentDisputed, WebhookReceived, WebhookRejected } from './events.js';
import { type Ctx, background, now } from './gateway/ctx.js';
import { Code, EgypayError, errInvalidSignature, errNotFound, errStaleCallback } from './gateway/errors.js';
import { type IncomingRequest, type WebhookAck, type WebhookEvent, supports } from './gateway/gateway.js';
import { CENTRAL_OWNER, type Owner } from './gateway/scope.js';
import { lookUpCard } from './cards.js';
import type { Egypay } from './manager.js';
import type { Applied, Payments } from './payments.js';
import { fromWebhook } from './payments.js';
import { type Scope, ScopeCentral, tenantScope, withTenant } from './scope.js';
import * as store from './store/store.js';
import type { PaymentTransaction, WebhookReceipt } from './store/store.js';
import { configDriverNames } from './config.js';

/** A webhook receipt claimed this long ago by a worker that never finished is claimed again. */
const receiptStaleSeconds = 300;

/** What happened to a webhook. */
export type WebhookOutcomeKind = 'processed' | 'amount_mismatch' | 'queued' | 'duplicate' | 'ignored' | 'rejected' | 'failed';

/**
 * What happened to a webhook: its kind, the payment's reference (processed, amount mismatch) or
 * a reason (ignored, rejected, failed).
 */
export interface WebhookOutcome {
  kind: WebhookOutcomeKind;
  reference: string;
  reason: string;
}

const outcome = (kind: WebhookOutcomeKind, fields: Partial<WebhookOutcome> = {}): WebhookOutcome => ({
  kind,
  reference: '',
  reason: '',
  ...fields,
});

/** The HTTP answer to a webhook and what happened to it. */
export interface WebhookResponse {
  status: number;
  contentType: string;
  body: string;
  outcome: WebhookOutcome;
}

/** The queued processing of a stored webhook receipt. */
export class ProcessWebhook {
  constructor(
    readonly receiptId: bigint,
    readonly tenantId: string,
  ) {}

  /** The job as JSON. */
  toJSON(): Record<string, unknown> {
    return { receipt_id: Number(this.receiptId), tenant_id: this.tenantId };
  }

  /** Process the receipt with e. */
  async run(e: Egypay, ctx: Ctx = background): Promise<void> {
    await e
      .payments()
      .scope(scopeOfOwner(this.tenantId))
      .processReceipt(this.receiptId, withTenant(ctx, this.tenantId));
  }
}

/**
 * Queues webhook processing (EGYPAY_WEBHOOK_QUEUE); the worker calls Payments.processReceipt in
 * the job's tenant (ProcessWebhook.run).
 */
export interface JobDispatcher {
  dispatchWebhook(ctx: Ctx, job: ProcessWebhook, queue: string): Promise<void> | void;
}

function scopeOfOwner(owner: Owner): Scope {
  return owner === CENTRAL_OWNER ? ScopeCentral : tenantScope(owner);
}

const messageOf = (error: unknown) => (error instanceof Error ? error.message : String(error));

function rejectReason(error: unknown): string {
  if (!(error instanceof EgypayError)) return messageOf(error);
  switch (error.code) {
    case Code.UnknownDriver:
      return 'unknown payment driver';
    case Code.NotConfigured:
      return 'payment driver not configured';
    case Code.MissingSignature:
      return 'missing signature';
    case Code.InvalidSignature:
      return 'invalid signature';
    case Code.StaleCallback:
      return 'stale callback';
  }
  return error.message;
}

function webhookStatus(error: unknown): number {
  return error instanceof EgypayError ? error.webhookStatus() : 500;
}

function errorBody(reason: string): string {
  return JSON.stringify({ error: reason });
}

async function reject(p: Payments, ctx: Ctx, provider: string, owner: Owner, error: unknown): Promise<WebhookResponse> {
  const status = webhookStatus(error);
  const reason = rejectReason(error);
  const e = p.egypay();
  e.log().warn('egypay webhook rejected', { provider, tenant: owner, status, reason });
  await e.dispatchLogged(withTenant(ctx, owner), new WebhookRejected(provider, owner, reason, status));
  return { status, contentType: 'application/json', body: errorBody(reason), outcome: outcome('rejected', { reason }) };
}

/**
 * Verify a webhook for provider, store it once and apply it. The signature is checked before
 * anything is looked up or stored.
 */
export async function handleWebhook(p: Payments, ctx: Ctx, provider: string, request: IncomingRequest): Promise<WebhookResponse> {
  const owner = p.owner(ctx);
  let verified: [WebhookAck, WebhookEvent];
  try {
    verified = await verify(p, ctx, owner, provider, request);
  } catch (error) {
    return reject(p, ctx, provider, owner, error);
  }
  return receive(p, ctx, owner, provider, 'route', verified[0], verified[1]);
}

/**
 * Accept a webhook on the shared callback URL: the one gateway whose signature verifies it (of
 * EGYPAY_CALLBACK_GATEWAYS, or every configured gateway) takes it.
 */
export async function handleAnyWebhook(p: Payments, ctx: Ctx, request: IncomingRequest): Promise<WebhookResponse> {
  const owner = p.owner(ctx);
  const config = p.egypay().config();
  const candidates = config.callbackGateways.length > 0 ? config.callbackGateways : configDriverNames(config);
  const found: Array<{ name: string; ack: WebhookAck; event: WebhookEvent }> = [];
  for (const name of candidates) {
    // The header pre-filter only skips work; acceptance still needs a verified signature.
    let claims: boolean;
    try {
      const driver = await p.driverFor(owner, name, ctx);
      claims = driver.claimsWebhook(request);
    } catch {
      continue;
    }
    if (!claims) continue;
    try {
      const [ack, event] = await verify(p, ctx, owner, name, request);
      found.push({ name, ack, event });
    } catch {
      // not this gateway's
    }
  }
  if (found.length !== 1) {
    const driver = found.length > 1 ? 'several gateways (ambiguous)' : 'no gateway';
    return reject(p, ctx, '', owner, errInvalidSignature(driver));
  }
  return receive(p, ctx, owner, found[0]!.name, 'callback', found[0]!.ack, found[0]!.event);
}

async function verify(p: Payments, ctx: Ctx, owner: Owner, provider: string, request: IncomingRequest): Promise<[WebhookAck, WebhookEvent]> {
  const driver = await p.driverFor(owner, provider, ctx);
  const event = await driver.verifyWebhook(request, ctx);
  const tolerance = driver.webhookTolerance(p.egypay().config().webhook.tolerance);
  if (tolerance > 0 && event.signed_at !== null) {
    const at = BigInt(Math.floor(now(ctx).getTime() / 1000));
    let diff = at - event.signed_at;
    if (diff < 0n) diff = -diff;
    if (diff > BigInt(tolerance)) throw errStaleCallback(driver.config().driver);
  }
  return [driver.webhookAck(), event];
}

async function receive(
  p: Payments,
  ctx: Ctx,
  owner: Owner,
  provider: string,
  format: string,
  ack: WebhookAck,
  event: WebhookEvent,
): Promise<WebhookResponse> {
  const respond = (o: WebhookOutcome): WebhookResponse => ({ status: ack.status, contentType: ack.contentType, body: ack.body, outcome: o });
  const failed = (error: unknown): WebhookResponse => ({
    status: 500,
    contentType: 'application/json',
    body: '{"error":"processing failed"}',
    outcome: outcome('failed', { reason: messageOf(error) }),
  });
  const e = p.egypay();
  const tenant = owner;
  const sctx = p.in(ctx, owner);
  let fresh: boolean;
  let receipt: WebhookReceipt;
  try {
    fresh = await store.insertReceipt(sctx, tenant, provider, event, format);
    const found = await store.findReceipt(sctx, tenant, provider, event.event_key);
    if (found === null) throw errNotFound('webhook receipt');
    receipt = found;
  } catch (error) {
    e.log().error('egypay could not store a webhook receipt', { provider, error: messageOf(error) });
    return failed(error);
  }
  await e.dispatchLogged(withTenant(ctx, tenant), new WebhookReceived(provider, tenant, event, !fresh));

  if (!fresh && (receipt.status === 'processed' || receipt.status === 'ignored')) return respond(outcome('duplicate'));
  const config = e.config();
  if (config.webhook.queue) {
    const queue = e.queue();
    if (queue !== null) {
      // A repeat of an unprocessed event queues again: the job's claim lets one run.
      try {
        await queue.dispatchWebhook(ctx, new ProcessWebhook(receipt.id, tenant), config.webhook.queueName);
      } catch (error) {
        return failed(error);
      }
      return respond(outcome('queued'));
    }
  }
  try {
    return respond(await process(p, ctx, receipt));
  } catch (error) {
    return failed(error);
  }
}

/** Process a stored webhook receipt (the queued job's work). */
export async function processReceipt(p: Payments, ctx: Ctx, id: bigint): Promise<WebhookOutcome> {
  const owner = p.owner(ctx);
  const receipt = await store.findReceiptId(p.in(ctx, owner), id);
  if (receipt === null) throw errNotFound(`webhook receipt #${id}`);
  if (receipt.status === 'processed' || receipt.status === 'ignored') return outcome('duplicate');
  return process(p, ctx, receipt);
}

async function process(p: Payments, ctx: Ctx, receipt: WebhookReceipt): Promise<WebhookOutcome> {
  const owner: Owner = receipt.tenantId;
  const sctx = p.in(ctx, owner);
  const claimed = await store.claimReceipt(sctx, receipt.id, receiptStaleSeconds);
  // Another delivery (or worker) is processing it, or already did.
  if (!claimed) return outcome('duplicate');
  let result: WebhookOutcome;
  try {
    result = await processInner(p, ctx, owner, receipt);
  } catch (error) {
    p.egypay().log().error('egypay webhook processing failed', { provider: receipt.provider, receipt: String(receipt.id), error: messageOf(error) });
    await store.markReceipt(sctx, receipt.id, 'failed', null, messageOf(error));
    throw error;
  }
  switch (result.kind) {
    case 'processed':
      await store.markReceipt(sctx, receipt.id, 'processed', result.reference, null);
      break;
    case 'amount_mismatch':
      await store.markReceipt(sctx, receipt.id, 'processed', result.reference, 'amount mismatch');
      break;
    case 'ignored':
      await store.markReceipt(sctx, receipt.id, 'ignored', null, result.reason);
      break;
  }
  return result;
}

async function processInner(p: Payments, ctx: Ctx, owner: Owner, receipt: WebhookReceipt): Promise<WebhookOutcome> {
  const event = store.receiptEvent(receipt);
  const sctx = p.in(ctx, owner);
  let payment = await store.findForProvider(sctx, receipt.tenantId, receipt.provider, event.reference, event.provider_reference, event.transaction_id);
  if (payment === null) return outcome('ignored', { reason: 'no payment of this owner and provider matches the webhook' });
  if (event.kind === 'dispute') return dispute(p, ctx, owner, payment, event);
  const driver = await p.driverFor(owner, receipt.provider, ctx);
  const caps = driver.capabilities();
  // A refund or void event carries the refund's amount, not the payment's totals: when the
  // provider can be asked, its inquiry settles the totals instead. An event that asks for the
  // merchant's completion call goes through the inquiry, which completes it once.
  const trustPayload = caps.signature_covers_outcome && event.completion === null && (event.kind === 'payment' || !supports(caps, 'inquire'));
  let result: Applied;
  if (trustPayload) {
    const u = fromWebhook(event);
    u.policy = driver.config().amountPolicy();
    result = await p.apply(ctx, owner, payment.id, u);
    // A paid payment that asked to save the card, on a webhook without a card: the driver's
    // inquiry is where it finds the card (best effort).
    await lookUpCard(p, ctx, owner, event, driver, result);
  } else {
    // The signature proves who sent it, not what happened: ask the provider, with the ids the
    // (verified) callback carries.
    payment = await p.rememberIds(ctx, payment, event.provider_reference, event.transaction_id);
    result = await p.syncPayment(ctx, payment);
  }
  const reference = result.payment?.reference ?? '';
  return result.mismatch ? outcome('amount_mismatch', { reference }) : outcome('processed', { reference });
}

async function dispute(p: Payments, ctx: Ctx, owner: Owner, payment: PaymentTransaction, event: WebhookEvent): Promise<WebhookOutcome> {
  if (event.dispute === null) return outcome('ignored', { reason: 'a dispute event without a dispute' });
  const d = event.dispute;
  const note = 'dispute ' + d.id + ' ' + d.state;
  const sctx = p.in(ctx, owner);
  const status = payment.status;
  await store.transaction(sctx, async () => {
    await store.recordEvent(sctx, payment.id, status, status, 'webhook', event.raw_status, note, event.raw);
    await store.flagReview(sctx, payment.id, 'dispute: ' + d.id + ' (' + d.state + ')');
  });
  let updated: PaymentTransaction | null = null;
  try {
    updated = await store.findId(sctx, payment.id);
  } catch {
    // the payment as it was
  }
  await p.egypay().dispatchLogged(withTenant(ctx, owner), new PaymentDisputed(updated ?? payment, d, event.amount));
  return outcome('processed', { reference: payment.reference });
}

/**
 * Process again the owner's receipts whose processing failed (last tried more than olderThanMs
 * ago, at most limit, fewer than maxAttempts tries); how many it tried and how many succeeded.
 */
export async function retryWebhooks(p: Payments, ctx: Ctx, olderThanMs: number, limit: number, maxAttempts: number): Promise<{ tried: number; succeeded: number }> {
  const owner = p.owner(ctx);
  const before = new Date(store.now(ctx).getTime() - olderThanMs);
  const receipts = await store.retryableReceipts(p.in(ctx, owner), owner, before, limit, maxAttempts);
  let succeeded = 0;
  for (const receipt of receipts) {
    try {
      await process(p, ctx, receipt);
      succeeded++;
    } catch {
      // counted as not succeeded
    }
  }
  return { tried: receipts.length, succeeded };
}
