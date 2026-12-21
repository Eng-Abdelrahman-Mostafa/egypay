// Remaining port: everything else of routed.go (the routed checkout: Intent/Decision/Execute,
// quotes, fallbacks). Only the columns an attempt records are here.
/** The rules-routed checkout. */
import type { Money } from './gateway/money.js';
import type { PaymentIntent } from './store/intents.js';
import type { NewTransaction } from './store/store.js';

/** What a rules-routed attempt records on its transaction. */
export interface RoutedColumns {
  baseAmount: Money | null;
  fxQuoteId: bigint | null;
  routingRule: string | null;
}

/** Copy the columns (and the intent) onto a new transaction; null columns add only the intent. */
export function fillRouted(c: RoutedColumns | null, n: NewTransaction, intent: PaymentIntent | null): void {
  if (intent !== null) n.intentId = intent.id;
  if (c === null) return;
  n.baseAmount = c.baseAmount;
  n.fxQuoteId = c.fxQuoteId;
  n.routingRule = c.routingRule;
}
