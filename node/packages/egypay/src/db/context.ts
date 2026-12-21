import { AsyncLocalStorage } from 'node:async_hooks';

/**
 * The database transaction a piece of code runs in, tracked across awaits. egypay's own
 * transactions enter it, and an application binds its transaction with `withinTransaction`, so
 * that a provider call made inside either is refused (R52) and outbox events wait for the commit.
 */
export interface TransactionFrame {
  /** The transaction handle (a Knex transaction, or the application's). */
  readonly trx: unknown;
  /** The connection (storage) the transaction belongs to. */
  readonly connection: unknown;
  /** True for the outermost transaction: only it may run again after a deadlock. */
  readonly outermost: boolean;
  /** True when the application owns this transaction (egypay never commits it). */
  readonly foreign: boolean;
  /** Callbacks to run after the outermost transaction commits. */
  readonly afterCommit: Array<() => Promise<void> | void>;
  /** The enclosing frame. */
  readonly parent: TransactionFrame | undefined;
}

export const transactionStorage = new AsyncLocalStorage<TransactionFrame>();

/** The transaction the current code runs in, if any. */
export function currentTransaction(): TransactionFrame | undefined {
  return transactionStorage.getStore();
}

/** Whether the current code runs inside a database transaction (egypay's or a bound one). */
export function inTransaction(): boolean {
  return transactionStorage.getStore() !== undefined;
}

/** Run code outside any transaction (provider calls after a commit). */
export function outsideTransaction<T>(fn: () => T): T {
  return transactionStorage.exit(fn);
}
