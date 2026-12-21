// Remaining port: FakePayouts, the Payouts service (payment_payouts) and its helpers of
// payouts.go. Only the driver types the manager holds are here.
/** Payouts: sending money out (a seller's earnings, a refund to a wallet). */
import type { DriverConfig } from './gateway/config.js';
import type { Ctx } from './gateway/ctx.js';
import type { Money } from './gateway/money.js';

/** Where a payout goes. */
export interface PayoutRequest {
  amount: Money;
  /** wallet, bank, card, instapay, … (the driver decides what it accepts). */
  method: string;
  /** The recipient's account: wallet number, IBAN, card token. Stored encrypted. */
  destination: string;
  recipient_name: string | null;
  /** The same key returns the first payout. */
  idempotency_key: string;
  /** Driver-specific fields (bank code, …). */
  options: Record<string, unknown>;
}

/** A payout's state at the provider. */
export type PayoutStatus = 'pending' | 'succeeded' | 'failed';

/** What a payout driver reports. */
export interface PayoutResult {
  status: PayoutStatus;
  /** The provider's id for the transfer. */
  providerReference: string | null;
  /** The provider's answer, redacted. */
  raw: unknown;
}

/** A payout provider. */
export interface PayoutGateway {
  /** The driver name. */
  name(): string;
  /** Send money; reference is egypay's unique reference for this payout. */
  send(ctx: Ctx, config: DriverConfig, reference: string, request: PayoutRequest): Promise<PayoutResult>;
  /** Ask the provider for a payout's state. */
  status(ctx: Ctx, config: DriverConfig, reference: string, providerReference: string | null): Promise<PayoutResult>;
}

/** @internal The built-in payout drivers (FakePayouts once ported). */
export function builtInPayouts(): PayoutGateway[] {
  return [];
}
