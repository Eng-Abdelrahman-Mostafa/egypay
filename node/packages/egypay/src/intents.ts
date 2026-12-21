// Remaining port: the intent service of intents.go (Intents, the picker, RefundInBase, …).
// Only what the payment service needs for attempts of an intent is here.
/** Payment intents: one order paid by one of several attempts. */
import type { Ctx } from './gateway/ctx.js';
import type { Status } from './gateway/status.js';
import { isPaid } from './gateway/status.js';
import { decodeJson, isObject, toValue } from './gateway/json.js';
import type { Update } from './payments.js';
import { normalizeCountry } from './payments.js';
import { claimIntentPaid, findIntentId, intentAttempts, lockIntent } from './store/intents.js';
import { lock } from './store/store.js';
import type { PaymentTransaction } from './store/store.js';

/**
 * Whether an attempt may ask its provider to complete: not when another attempt of its intent
 * already won, or another live attempt claimed a completion.
 */
export async function intentAllowsCompletion(ctx: Ctx, payment: PaymentTransaction): Promise<boolean> {
  if (payment.intentId === null) return true;
  // The payment's row first, then the intent's: the order a status report takes them in, so a
  // completion claim and a settlement of the same attempt never wait on each other.
  await lock(ctx, payment.id);
  const intent = await lockIntent(ctx, payment.intentId);
  if (intent.paidTransactionId !== null && intent.paidTransactionId !== payment.id) return false;
  for (const other of await intentAttempts(ctx, payment.intentId)) {
    if (
      other.id !== payment.id &&
      other.completionRequestedAt !== null &&
      other.status !== 'failed' &&
      other.status !== 'expired' &&
      other.status !== 'cancelled'
    ) {
      return false;
    }
  }
  return true;
}

function plannedCountry(decision: string): string | null {
  let plan: unknown;
  try {
    plan = toValue(decodeJson(decision));
  } catch {
    return null;
  }
  if (!isObject(plan) || plan.country_sensitive !== true) return null;
  const country = plan.country;
  if (!isObject(country)) return null;
  return typeof country.value === 'string' ? country.value : null;
}

/**
 * The review reason of a status report for an attempt of an intent: a payer from another country
 * than the one the route was chosen for, and a second paid attempt (the customer paid twice).
 */
export async function intentReview(ctx: Ctx, current: PaymentTransaction, u: Update, transition: boolean, target: Status, review: string): Promise<string> {
  if (current.intentId === null) return review;
  const join = (reason: string) => {
    review = review === '' ? reason : review + '; ' + reason;
  };
  const reported = u.payerCountry === null ? '' : normalizeCountry(u.payerCountry);
  let paidFrom = '';
  if (transition && target === 'paid') {
    paidFrom = reported;
    if (paidFrom === '' && current.payerCountry !== null) paidFrom = current.payerCountry;
  } else if (!transition && isPaid(current.status) && current.payerCountry === null) {
    paidFrom = reported;
  }
  if (paidFrom !== '') {
    const intent = await findIntentId(ctx, current.intentId);
    if (intent !== null && intent.routingDecision !== null) {
      const routed = plannedCountry(intent.routingDecision);
      if (routed !== null && routed !== paidFrom) join(`country_mismatch: routed ${routed}, card ${paidFrom}`);
    }
  }
  if (transition && target === 'paid') {
    const intent = await lockIntent(ctx, current.intentId);
    const won = intent.paidTransactionId !== null ? intent.paidTransactionId === current.id : await claimIntentPaid(ctx, intent.id, current.id);
    if (!won) join(`intent ${intent.reference} was already paid by another attempt: the customer paid twice`);
  }
  return review;
}
