/**
 * Fee rules: the gateway's cost and the platform's commission per transaction, the surcharge a
 * customer pays for choosing a gateway or method, and the net settlement, grouped per currency
 * (amounts in different currencies are never added together).
 *
 *     const schedule = new Schedule()
 *       // Paymob cards: 2.75% + 3 EGP.
 *       .gateway(percentBps(275).plusFixed(300n).forProvider('paymob').forMethod('card'))
 *       // Fawry: 1.5%, at least 2.5 EGP, at most 15 EGP.
 *       .gateway(percentBps(150).min(250n).max(1500n).forProvider('fawry'))
 *       // Platform commission: 5% of everything.
 *       .commission(percentBps(500));
 *     const b = schedule.quote('paymob', egp(100_000), 'card', false);
 *     // b.gateway_cost.minor === 3050n, b.commission.minor === 5000n, b.net.minor === 91950n
 */
import type { Currency, Money } from '../gateway/money.js';

const I64_MAX = 2n ** 63n - 1n;

function asciiEqualFold(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  const lower = (s: string) => s.replace(/[A-Z]/g, (c) => c.toLowerCase());
  return lower(a) === lower(b);
}

const saturate = (v: bigint) => (v > I64_MAX ? I64_MAX : v);

/**
 * A fee: a percentage in basis points (1/100 of a percent) plus a fixed amount in minor units,
 * clamped to a minimum and maximum, applying to the transactions its filters match. The builder
 * methods return a new rule.
 */
export class Rule {
  /** The percentage in basis points (275 = 2.75%). */
  bps = 0;
  /** The fixed part in minor units of the transaction's currency. */
  fixed_minor = 0n;
  /** The minimum fee in minor units. */
  min_minor: bigint | null = null;
  /** The maximum fee in minor units. */
  max_minor: bigint | null = null;
  /** Restricts the rule to this provider (driver config name). */
  provider: string | null = null;
  /** Restricts the rule to this currency (ISO code). */
  currency: string | null = null;
  /** Restricts the rule to this method kind (card, wallet, kiosk, …). */
  method: string | null = null;
  /** A name for reports ("card processing", "platform commission"). */
  name: string | null = null;

  constructor(fields: Partial<Pick<Rule, RuleField>> = {}) {
    Object.assign(this, fields);
  }

  #with(fields: Partial<Pick<Rule, RuleField>>): Rule {
    return new Rule({ ...this.fields(), ...fields });
  }

  /** The rule's fields. */
  fields(): Pick<Rule, RuleField> {
    const { bps, fixed_minor, min_minor, max_minor, provider, currency, method, name } = this;
    return { bps, fixed_minor, min_minor, max_minor, provider, currency, method, name };
  }

  /** Set the fixed part. */
  plusFixed(minor: bigint): Rule {
    return this.#with({ fixed_minor: minor });
  }

  /** Clamp the fee to at least minor. */
  min(minor: bigint): Rule {
    return this.#with({ min_minor: minor });
  }

  /** Clamp the fee to at most minor. */
  max(minor: bigint): Rule {
    return this.#with({ max_minor: minor });
  }

  /** Restrict the rule to provider. */
  forProvider(provider: string): Rule {
    return this.#with({ provider });
  }

  /** Restrict the rule to currency (upper-cased). */
  forCurrency(currency: string): Rule {
    return this.#with({ currency: currency.replace(/[a-z]/g, (c) => c.toUpperCase()) });
  }

  /** Restrict the rule to a method kind. */
  forMethod(method: string): Rule {
    return this.#with({ method });
  }

  /** Name the rule. */
  named(name: string): Rule {
    return this.#with({ name });
  }

  /** Whether the rule applies to provider, currency and method ('' = no method). */
  matches(provider: string, currency: Currency, method: string): boolean {
    return (
      (this.provider === null || this.provider === provider) &&
      (this.currency === null || asciiEqualFold(this.currency, currency)) &&
      (this.method === null || (method !== '' && this.method === method))
    );
  }

  /** How specific the rule is (more filters win). */
  specificity(): number {
    return [this.provider, this.currency, this.method].filter((f) => f !== null).length;
  }

  /** Percent (rounded half up) + fixed, clamped to min and max, on max(amount, 0). */
  #raw(amount: Money): { fee: bigint; gross: bigint } {
    const gross = amount.minor > 0n ? amount.minor : 0n;
    let fee = (gross * BigInt(this.bps) + 5_000n) / 10_000n + this.fixed_minor;
    if (this.min_minor !== null && fee < this.min_minor) fee = this.min_minor;
    if (this.max_minor !== null && fee > this.max_minor) fee = this.max_minor;
    return { fee, gross };
  }

  /** @internal The unclamped fee (surcharges). */
  rawFee(amount: Money): bigint {
    return this.#raw(amount).fee;
  }

  /** The fee on amount, rounded half up to the minor unit, never more than the amount. */
  fee(amount: Money): Money {
    const raw = this.#raw(amount);
    const gross = raw.gross;
    let fee = raw.fee;
    if (fee < 0n) fee = 0n;
    if (fee > gross) fee = gross;
    return { minor: saturate(fee), currency: amount.currency };
  }

  toJSON(): Pick<Rule, RuleField> {
    return this.fields();
  }
}

type RuleField = 'bps' | 'fixed_minor' | 'min_minor' | 'max_minor' | 'provider' | 'currency' | 'method' | 'name';

/** A percentage fee in basis points. */
export function percentBps(bps: number): Rule {
  return new Rule({ bps });
}

/** A fixed fee in minor units. */
export function fixed(minor: bigint): Rule {
  return new Rule({ fixed_minor: minor });
}

/** The fees on one transaction. */
export interface Breakdown {
  /** What the customer paid. */
  gross: Money;
  /** What the gateway keeps. */
  gateway_cost: Money;
  /** The platform's commission. */
  commission: Money;
  /** What is left: gross − gateway cost − commission (never below zero). */
  net: Money;
  /** The names of the rules that applied (gateway cost first). */
  rules: string[];
}

/** The totals for one currency. */
export interface Totals {
  /** The number of transactions counted. */
  count: number;
  gross: Money;
  gateway_cost: Money;
  commission: Money;
  net: Money;
}

function best(rules: Rule[], provider: string, currency: Currency, method: string): Rule | null {
  let out: Rule | null = null;
  for (const rule of rules) {
    if (!rule.matches(provider, currency, method)) continue;
    if (out === null || rule.specificity() > out.specificity()) out = rule;
  }
  return out;
}

/**
 * Gateway-cost, commission and surcharge rules. For each, the most specific matching rule
 * applies (ties: the first added).
 */
export class Schedule {
  /** The gateway cost rules. */
  gatewayRules: Rule[] = [];
  /** The commission rules. */
  commissionRules: Rule[] = [];
  /** The customer surcharge rules: added to what the customer pays for a gateway or method. */
  surchargeRules: Rule[] = [];

  /** Add a gateway-cost rule. */
  gateway(rule: Rule): this {
    this.gatewayRules.push(rule);
    return this;
  }

  /** Add a commission rule. */
  commission(rule: Rule): this {
    this.commissionRules.push(rule);
    return this;
  }

  /** Add a customer surcharge rule. */
  surcharge(rule: Rule): this {
    this.surchargeRules.push(rule);
    return this;
  }

  /**
   * The surcharge for paying amount through provider with method ('' = none); zero when no rule
   * matches. A surcharge isn't capped by the amount: it is added to it.
   */
  surchargeFor(provider: string, amount: Money, method: string): Money {
    const rule = best(this.surchargeRules, provider, amount.currency, method);
    if (rule === null) return { minor: 0n, currency: amount.currency };
    const fee = rule.rawFee(amount);
    return { minor: saturate(fee < 0n ? 0n : fee), currency: amount.currency };
  }

  /**
   * The fees on amount paid through provider with method ('' = none). A transaction paid from
   * the customer's balance (no gateway involved) is free of both.
   */
  quote(provider: string, amount: Money, method: string, paidFromBalance: boolean): Breakdown {
    const zero: Money = { minor: 0n, currency: amount.currency };
    const rules: string[] = [];
    let gatewayCost = zero;
    let commission = zero;
    if (!paidFromBalance) {
      const gatewayRule = best(this.gatewayRules, provider, amount.currency, method);
      const commissionRule = best(this.commissionRules, provider, amount.currency, method);
      for (const rule of [gatewayRule, commissionRule]) {
        if (rule !== null && rule.name !== null) rules.push(rule.name);
      }
      if (gatewayRule !== null) gatewayCost = gatewayRule.fee(amount);
      if (commissionRule !== null) commission = commissionRule.fee(amount);
    }
    const net = amount.minor - gatewayCost.minor - commission.minor;
    return {
      gross: amount,
      gateway_cost: gatewayCost,
      commission,
      net: { minor: net > 0n ? net : 0n, currency: amount.currency },
      rules,
    };
  }

  /** Total breakdowns per currency code. */
  summarize(breakdowns: Breakdown[]): Map<string, Totals> {
    const totals = new Map<string, Totals>();
    for (const b of breakdowns) {
      const code = b.gross.currency;
      let entry = totals.get(code);
      if (entry === undefined) {
        const zero = () => ({ minor: 0n, currency: code });
        entry = { count: 0, gross: zero(), gateway_cost: zero(), commission: zero(), net: zero() };
        totals.set(code, entry);
      }
      entry.count++;
      entry.gross = { minor: entry.gross.minor + b.gross.minor, currency: code };
      entry.gateway_cost = { minor: entry.gateway_cost.minor + b.gateway_cost.minor, currency: code };
      entry.commission = { minor: entry.commission.minor + b.commission.minor, currency: code };
      entry.net = { minor: entry.net.minor + b.net.minor, currency: code };
    }
    return totals;
  }

  toJSON(): { gateway: Rule[]; commission: Rule[]; surcharge: Rule[] } {
    return { gateway: this.gatewayRules, commission: this.commissionRules, surcharge: this.surchargeRules };
  }
}

/** An empty schedule (no fees). */
export function newSchedule(): Schedule {
  return new Schedule();
}

/** The currency codes of a summary, sorted. */
export function currencies(totals: Map<string, Totals>): string[] {
  return [...totals.keys()].sort();
}
