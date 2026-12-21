import { errInvalidRequest } from './errors.js';

/** A payment's status. */
export const Status = {
  Pending: 'pending',
  RequiresAction: 'requires_action',
  Authorized: 'authorized',
  Paid: 'paid',
  PartiallyRefunded: 'partially_refunded',
  Refunded: 'refunded',
  Voided: 'voided',
  Failed: 'failed',
  Expired: 'expired',
  Cancelled: 'cancelled',
} as const;
export type Status = (typeof Status)[keyof typeof Status];

export const allStatuses: readonly Status[] = [
  'pending',
  'requires_action',
  'authorized',
  'paid',
  'partially_refunded',
  'refunded',
  'voided',
  'failed',
  'expired',
  'cancelled',
];

/** Parse a status name. */
export function parseStatus(value: string): Status {
  if ((allStatuses as readonly string[]).includes(value)) return value as Status;
  throw errInvalidRequest(`\`${value}\` is not a payment status`);
}

/** Paid, partially refunded or refunded: money arrived. */
export function isPaid(s: Status): boolean {
  return s === 'paid' || s === 'partially_refunded' || s === 'refunded';
}

/** Pending, requires action or authorized. */
export function isOpen(s: Status): boolean {
  return s === 'pending' || s === 'requires_action' || s === 'authorized';
}

/** Failed, expired, cancelled or voided. */
export function isUnsuccessful(s: Status): boolean {
  return s === 'failed' || s === 'expired' || s === 'cancelled' || s === 'voided';
}

function rank(s: Status): number {
  switch (s) {
    case 'pending':
      return 0;
    case 'requires_action':
      return 1;
    case 'authorized':
      return 2;
    case 'failed':
    case 'expired':
    case 'cancelled':
      return 3;
    case 'paid':
      return 4;
    case 'partially_refunded':
      return 5;
  }
  return 6;
}

/** Whether a payment may move from one status to another (forward only, R5). */
export function canTransition(from: Status, to: Status): boolean {
  if (from === to) return false;
  switch (from) {
    case 'refunded':
    case 'voided':
      return false;
    case 'failed':
    case 'expired':
    case 'cancelled':
      return to === 'authorized' || to === 'paid';
    case 'paid':
    case 'partially_refunded':
      return to === 'partially_refunded' || to === 'refunded' || to === 'voided';
    case 'authorized':
      return to !== 'pending' && to !== 'requires_action';
  }
  return rank(to) > rank(from);
}
