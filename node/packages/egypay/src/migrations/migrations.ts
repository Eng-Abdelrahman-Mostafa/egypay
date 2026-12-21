/**
 * egypay's tables. The migration names and the resulting tables, columns and indexes are the same
 * as every other egypay implementation's (spec/schema.yaml and the db.schema vectors), so
 * applications in different languages can share one database: a database migrated by one
 * implementation is up to date for the others.
 */
import type { Knex } from 'knex';
import { Blueprint, alterSql, createSql, quote } from './blueprint.js';
import type { Dialect } from './dialect.js';

/** What a migration runs with. */
export interface MigrationContext {
  /** The database engine. */
  readonly dialect: Dialect;
  /** The tenant whose own database this is (database-per-tenant), or null. */
  readonly tenant: string | null;
}

/** A named schema change, run once and recorded in the `migrations` table. */
export interface Migration {
  /** The unique name; names sort in the order the migrations run. */
  readonly name: string;
  /** Applies the change on db (the migration's transaction). */
  run(db: Knex | Knex.Transaction, ctx: MigrationContext): Promise<void>;
}

async function exec(db: Knex | Knex.Transaction, statements: string[]): Promise<void> {
  for (const sql of statements) await db.raw(sql);
}

function create(name: string, define: (t: Blueprint) => void): Migration['run'] {
  return async (db, ctx) => {
    const t = new Blueprint(ctx.dialect);
    define(t);
    await exec(db, createSql(name, t));
  };
}

async function alter(db: Knex | Knex.Transaction, ctx: MigrationContext, name: string, define: (t: Blueprint) => void): Promise<void> {
  const t = new Blueprint(ctx.dialect);
  define(t);
  await exec(db, alterSql(name, t));
}

const TIMESTAMPS_7 = ['authorized_at', 'paid_at', 'failed_at', 'refunded_at', 'voided_at', 'expired_at', 'cancelled_at'];

const ALL: readonly Migration[] = [
  {
    name: '2026_01_01_000001_create_payment_transactions_table',
    run: create('payment_transactions', (t) => {
      t.id();
      t.string('tenant_key', 64).default('');
      t.string('provider', 64);
      t.string('driver', 64);
      t.string('reference', 64);
      t.string('provider_reference').nullable();
      t.string('transaction_id').nullable();
      t.string('idempotency_key').nullable();
      t.string('fingerprint', 64).nullable();
      t.bigInteger('amount_minor');
      t.bigInteger('refunded_minor').defaultNumber(0);
      t.string('currency', 3);
      t.string('status', 32);
      t.string('raw_status').nullable();
      t.string('method').nullable();
      t.string('description').nullable();
      t.text('action').nullable();
      t.text('customer').nullable();
      t.text('metadata').nullable();
      t.text('raw_request').nullable();
      t.text('raw_response').nullable();
      t.text('last_error').nullable();
      for (const c of TIMESTAMPS_7) t.timestamp(c).nullable();
      t.timestamps();
      t.unique('payment_tx_tenant_reference_unique', 'tenant_key', 'reference');
      t.unique('payment_tx_tenant_idempotency_unique', 'tenant_key', 'idempotency_key');
      t.index('payment_tx_tenant_provider_ref_index', 'tenant_key', 'provider', 'provider_reference');
      t.index('payment_tx_tenant_provider_txn_index', 'tenant_key', 'provider', 'transaction_id');
      t.index('payment_tx_status_created_index', 'status', 'created_at');
    }),
  },
  {
    name: '2026_01_01_000002_create_payment_transaction_events_table',
    run: create('payment_transaction_events', (t) => {
      t.id();
      t.bigInteger('payment_transaction_id');
      t.string('from_status', 32).nullable();
      t.string('to_status', 32);
      t.string('source', 32);
      t.string('raw_status').nullable();
      t.text('note').nullable();
      t.text('payload').nullable();
      t.timestamp('created_at').nullable();
      t.index('payment_tx_events_tx_index', 'payment_transaction_id');
    }),
  },
  {
    name: '2026_01_01_000003_create_payment_refunds_table',
    run: create('payment_refunds', (t) => {
      t.id();
      t.bigInteger('payment_transaction_id');
      t.string('tenant_key', 64).default('');
      t.string('refund_reference', 64);
      t.string('idempotency_key').nullable();
      t.bigInteger('amount_minor');
      t.string('currency', 3);
      t.string('status', 32);
      t.string('reason').nullable();
      t.string('provider_id').nullable();
      t.text('raw').nullable();
      t.text('last_error').nullable();
      t.timestamps();
      t.index('payment_refunds_tx_index', 'payment_transaction_id');
      t.unique('payment_refunds_tenant_reference_unique', 'tenant_key', 'refund_reference');
      t.unique('payment_refunds_tx_idempotency_unique', 'payment_transaction_id', 'idempotency_key');
    }),
  },
  {
    name: '2026_01_01_000004_create_payment_webhook_receipts_table',
    run: create('payment_webhook_receipts', (t) => {
      t.id();
      t.string('tenant_key', 64).default('');
      t.string('provider', 64);
      t.string('event_key', 191);
      t.string('status', 32);
      t.string('reference').nullable();
      t.integer('attempts').defaultNumber(0);
      t.text('event');
      t.text('last_error').nullable();
      t.timestamp('processed_at').nullable();
      t.timestamps();
      t.unique('payment_webhooks_provider_tenant_event_unique', 'provider', 'tenant_key', 'event_key');
      t.index('payment_webhooks_status_updated_index', 'status', 'updated_at');
    }),
  },
  { name: '2026_12_18_000001_rename_tenant_key_to_tenant_id', run: renameTenantKey },
  { name: '2026_12_18_000002_add_routing_columns_to_payment_tables', run: addRoutingColumns },
  {
    name: '2026_12_18_000003_create_payment_intents_table',
    run: create('payment_intents', (t) => {
      t.id();
      t.string('tenant_id', 64).default('');
      t.string('reference', 64);
      t.string('idempotency_key').nullable();
      t.string('fingerprint', 64).nullable();
      t.bigInteger('amount_minor');
      t.string('currency', 3);
      t.string('status', 32);
      t.string('description').nullable();
      t.text('customer').nullable();
      t.text('items').nullable();
      t.text('metadata').nullable();
      t.text('options').nullable();
      t.string('beneficiary_id', 64).default('');
      t.bigInteger('paid_transaction_id').nullable();
      t.timestamp('paid_at').nullable();
      t.timestamps();
      t.unique('payment_intents_tenant_reference_unique', 'tenant_id', 'reference');
      t.unique('payment_intents_tenant_idempotency_unique', 'tenant_id', 'idempotency_key');
    }),
  },
  {
    name: '2026_12_18_000004_create_payment_outbox_table',
    run: create('payment_outbox', (t) => {
      t.id();
      t.string('tenant_id', 64).default('');
      t.bigInteger('payment_transaction_id');
      t.string('kind', 32);
      t.string('dedupe_key', 191);
      t.text('payload');
      t.string('status', 16);
      t.integer('attempts').defaultNumber(0);
      t.text('last_error').nullable();
      t.timestamp('claimed_at').nullable();
      t.timestamp('delivered_at').nullable();
      t.timestamps();
      t.unique('payment_outbox_tenant_dedupe_unique', 'tenant_id', 'dedupe_key');
      t.index('payment_outbox_status_updated_index', 'status', 'updated_at');
    }),
  },
  {
    name: '2026_12_18_000005_create_payment_saved_cards_table',
    run: create('payment_saved_cards', (t) => {
      t.id();
      t.string('tenant_id', 64).default('');
      t.string('provider', 64);
      t.string('customer', 191);
      t.string('reference', 64);
      t.string('status', 16);
      t.text('token').nullable();
      t.string('token_hash', 64).nullable();
      t.string('last_four', 4).nullable();
      t.string('brand', 32).nullable();
      t.integer('expiry_month').nullable();
      t.integer('expiry_year').nullable();
      t.flag('is_default', false);
      t.timestamps();
      t.unique('payment_cards_tenant_reference_unique', 'tenant_id', 'reference');
      t.index('payment_cards_tenant_customer_index', 'tenant_id', 'provider', 'customer');
      t.index('payment_cards_tenant_token_index', 'tenant_id', 'provider', 'token_hash');
    }),
  },
  {
    name: '2026_12_18_000006_create_payment_payouts_table',
    run: create('payment_payouts', (t) => {
      t.id();
      t.string('tenant_id', 64).default('');
      t.string('provider', 64);
      t.string('reference', 64);
      t.string('idempotency_key', 191);
      t.bigInteger('amount_minor');
      t.string('currency', 3);
      t.string('method', 32);
      t.text('destination');
      t.string('destination_hint', 64).nullable();
      t.string('status', 16);
      t.string('provider_reference').nullable();
      t.text('raw').nullable();
      t.text('last_error').nullable();
      t.timestamp('completed_at').nullable();
      t.timestamps();
      t.unique('payment_payouts_tenant_reference_unique', 'tenant_id', 'reference');
      t.unique('payment_payouts_tenant_idempotency_unique', 'tenant_id', 'idempotency_key');
      t.index('payment_payouts_status_updated_index', 'status', 'updated_at');
    }),
  },
  { name: '2026_12_19_000001_add_multi_currency_columns', run: addMultiCurrencyColumns },
  {
    name: '2026_12_19_000002_create_payment_fx_quotes_table',
    run: create('payment_fx_quotes', (t) => {
      t.id();
      t.string('tenant_id', 64).default('');
      t.string('reference', 32);
      t.bigInteger('intent_id');
      t.integer('generation').defaultNumber(1);
      t.bigInteger('base_minor');
      t.string('base_currency', 3);
      t.string('presentment_currency', 3);
      t.string('rate', 64);
      t.string('per', 64);
      t.string('rate_date', 10).nullable();
      t.string('rate_provider', 64);
      t.string('rounding', 16);
      t.integer('markup_bps').defaultNumber(0);
      t.timestamp('expires_at');
      t.timestamps();
      t.unique('payment_fx_quotes_tenant_reference_unique', 'tenant_id', 'reference');
      t.unique('payment_fx_quotes_intent_currency_unique', 'tenant_id', 'intent_id', 'presentment_currency', 'generation');
    }),
  },
  {
    name: '2026_12_19_000003_create_payment_provider_customers_table',
    run: create('payment_provider_customers', (t) => {
      t.id();
      t.string('tenant_id', 64).default('');
      t.string('provider', 64);
      t.string('customer', 191);
      t.string('provider_customer_id', 191);
      t.timestamps();
      t.unique('payment_provider_customers_unique', 'tenant_id', 'provider', 'customer');
    }),
  },
  {
    name: '2026_12_19_000004_create_payment_routing_rules_table',
    run: create('payment_routing_rules', (t) => {
      t.id();
      t.string('tenant_id', 64).default('');
      t.string('rule_id', 64);
      t.integer('position').defaultNumber(0);
      t.bigInteger('priority').defaultNumber(0);
      t.flag('enabled', true);
      t.flag('locked', false);
      t.text('body');
      t.integer('version').defaultNumber(1);
      t.string('updated_by', 191).nullable();
      t.timestamps();
      t.unique('payment_routing_rules_tenant_rule_unique', 'tenant_id', 'rule_id');
      t.index('payment_routing_rules_tenant_enabled_index', 'tenant_id', 'enabled');
    }),
  },
];

/** Every payment table's migrations, in order. */
export function allMigrations(): Migration[] {
  return [...ALL];
}

/** The central database's migrations: every payment table. */
export function centralMigrations(): Migration[] {
  return allMigrations();
}

/**
 * Each tenant database's migrations (database-per-tenant isolation): the same set as the central
 * one. Run it with the `tenant` option so the rows already there become the tenant's.
 */
export function tenantMigrations(): Migration[] {
  return allMigrations();
}

/** The spatie/laravel-settings `settings` table, for the settings reader. */
export function settingsTableMigrations(): Migration[] {
  return [
    {
      name: '2019_12_31_000001_create_settings_table',
      run: create('settings', (t) => {
        t.id();
        t.string('group');
        t.string('name');
        t.flag('locked', false);
        t.json('payload');
        t.timestamps();
        t.unique('settings_group_name_unique', 'group', 'name');
      }),
    },
  ];
}

const LEGACY_TABLES = ['payment_transactions', 'payment_refunds', 'payment_webhook_receipts'];

async function renameTenantKey(db: Knex | Knex.Transaction, ctx: MigrationContext): Promise<void> {
  for (const name of LEGACY_TABLES) {
    await alter(db, ctx, name, (t) => t.renameColumn('tenant_key', 'tenant_id'));
  }
  if (ctx.tenant !== null && ctx.tenant !== '') {
    for (const name of LEGACY_TABLES) {
      await db.raw(`update ${quote(ctx.dialect, name)} set ${quote(ctx.dialect, 'tenant_id')} = ? where ${quote(ctx.dialect, 'tenant_id')} = ?`, [
        ctx.tenant,
        '',
      ]);
    }
  }
}

async function addRoutingColumns(db: Knex | Knex.Transaction, ctx: MigrationContext): Promise<void> {
  await alter(db, ctx, 'payment_transactions', (t) => {
    t.bigInteger('intent_id').nullable();
    t.string('collector', 16).default('');
    t.string('beneficiary_id', 64).default('');
    t.string('mirror_of', 64).nullable();
    t.flag('needs_review', false);
    t.text('review_reason').nullable();
    t.bigInteger('paid_minor').nullable();
    t.index('payment_tx_tenant_intent_index', 'tenant_id', 'intent_id');
    t.index('payment_tx_beneficiary_index', 'beneficiary_id');
  });
  await alter(db, ctx, 'payment_transaction_events', (t) => {
    t.string('tenant_id', 64).default('');
  });
  await db.raw(
    'UPDATE payment_transaction_events SET tenant_id = COALESCE((SELECT t.tenant_id FROM ' +
      "payment_transactions t WHERE t.id = payment_transaction_events.payment_transaction_id), '')",
  );
  await alter(db, ctx, 'payment_webhook_receipts', (t) => {
    t.timestamp('claimed_at').nullable();
    t.string('format', 64).nullable();
  });
}

async function addMultiCurrencyColumns(db: Knex | Knex.Transaction, ctx: MigrationContext): Promise<void> {
  const steps: Array<[string, (t: Blueprint) => void]> = [
    [
      'payment_intents',
      (t) => {
        t.text('routing_decision').nullable();
        t.string('rules_hash', 64).nullable();
        t.string('country', 2).nullable();
        t.text('context').nullable();
      },
    ],
    [
      'payment_transactions',
      (t) => {
        t.bigInteger('fx_quote_id').nullable();
        t.bigInteger('base_amount_minor').nullable();
        t.string('base_currency', 3).nullable();
        t.string('routing_rule', 64).nullable();
        t.bigInteger('settled_minor').nullable();
        t.string('settled_currency', 3).nullable();
        t.string('payer_country', 2).nullable();
        t.bigInteger('customer_paid_minor').nullable();
        t.string('customer_paid_currency', 3).nullable();
        t.timestamp('completion_requested_at').nullable();
      },
    ],
    ['payment_refunds', (t) => void t.bigInteger('base_amount_minor').nullable()],
    [
      'payment_saved_cards',
      (t) => {
        t.string('provider_customer', 191).nullable();
        t.string('kind', 16).default('card');
      },
    ],
  ];
  for (const [name, define] of steps) await alter(db, ctx, name, define);
}
