/** Joining a Lucid transaction. */
import type { Knex } from 'knex';
import type { Egypay } from '@eng-abdelrahman-mostafa/egypay';
import { errConfig } from '@eng-abdelrahman-mostafa/egypay';

/** What egypay needs of a Lucid transaction client. */
export interface LucidTransactionLike {
  getWriteClient(): Knex.Transaction;
}

/**
 * Run fn inside the application's Lucid transaction trx: egypay's queries join it, provider calls
 * are refused inside it and its events are delivered once it commits (never when it rolls back).
 */
export function withinLucidTransaction<T>(egypay: Egypay, trx: LucidTransactionLike, fn: () => Promise<T>): Promise<T> {
  const db = egypay.database();
  if (db === null) throw errConfig('egypay has no database');
  return db.withinTransaction(trx.getWriteClient(), fn);
}
