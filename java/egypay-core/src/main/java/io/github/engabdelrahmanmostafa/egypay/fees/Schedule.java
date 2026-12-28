package io.github.engabdelrahmanmostafa.egypay.fees;

import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Gateway-cost, commission and surcharge rules. For each, the most specific matching rule applies
 * (ties: the first added). Amounts in different currencies are never added together.
 */
public final class Schedule implements JsonEncodable {
  private final List<Rule> gatewayRules = new ArrayList<>();
  private final List<Rule> commissionRules = new ArrayList<>();
  private final List<Rule> surchargeRules = new ArrayList<>();

  public List<Rule> gatewayRules() {
    return gatewayRules;
  }

  public List<Rule> commissionRules() {
    return commissionRules;
  }

  public List<Rule> surchargeRules() {
    return surchargeRules;
  }

  public Schedule gateway(Rule rule) {
    gatewayRules.add(rule);
    return this;
  }

  public Schedule commission(Rule rule) {
    commissionRules.add(rule);
    return this;
  }

  public Schedule surcharge(Rule rule) {
    surchargeRules.add(rule);
    return this;
  }

  private static Rule best(List<Rule> rules, String provider, String currency, String method) {
    Rule out = null;
    for (Rule rule : rules) {
      if (!rule.matches(provider, currency, method)) {
        continue;
      }
      if (out == null || rule.specificity() > out.specificity()) {
        out = rule;
      }
    }
    return out;
  }

  /** The surcharge for paying amount through provider with method; zero when no rule matches. */
  public Money surchargeFor(String provider, Money amount, String method) {
    Rule rule = best(surchargeRules, provider, amount.currency(), method);
    if (rule == null) {
      return new Money(0, amount.currency());
    }
    BigInteger fee = rule.rawFee(amount);
    return new Money(Rule.saturate(fee.signum() < 0 ? BigInteger.ZERO : fee), amount.currency());
  }

  /**
   * The fees on amount paid through provider with method ("" = none); balance payments are free.
   */
  public Breakdown quote(String provider, Money amount, String method, boolean paidFromBalance) {
    Money zero = new Money(0, amount.currency());
    List<String> rules = new ArrayList<>();
    Money gatewayCost = zero;
    Money commission = zero;
    if (!paidFromBalance) {
      Rule gatewayRule = best(gatewayRules, provider, amount.currency(), method);
      Rule commissionRule = best(commissionRules, provider, amount.currency(), method);
      for (Rule rule : new Rule[] {gatewayRule, commissionRule}) {
        if (rule != null && rule.name() != null) {
          rules.add(rule.name());
        }
      }
      if (gatewayRule != null) {
        gatewayCost = gatewayRule.fee(amount);
      }
      if (commissionRule != null) {
        commission = commissionRule.fee(amount);
      }
    }
    BigInteger net =
        BigInteger.valueOf(amount.minor())
            .subtract(BigInteger.valueOf(gatewayCost.minor()))
            .subtract(BigInteger.valueOf(commission.minor()));
    long n = net.signum() > 0 ? Rule.saturate(net) : 0;
    return new Breakdown(amount, gatewayCost, commission, new Money(n, amount.currency()), rules);
  }

  /** Total breakdowns per currency code (sorted by code). */
  public Map<String, Totals> summarize(List<Breakdown> breakdowns) {
    Map<String, Totals> totals = new TreeMap<>();
    for (Breakdown b : breakdowns) {
      String code = b.gross().currency();
      Totals t = totals.get(code);
      if (t == null) {
        Money z = new Money(0, code);
        t = new Totals(0, z, z, z, z);
      }
      totals.put(
          code,
          new Totals(
              t.count() + 1,
              t.gross().plus(b.gross()),
              t.gatewayCost().plus(b.gatewayCost()),
              t.commission().plus(b.commission()),
              t.net().plus(b.net())));
    }
    return totals;
  }

  @Override
  public Json toJson() {
    return Json.obj(
        "gateway", gatewayRules, "commission", commissionRules, "surcharge", surchargeRules);
  }
}
