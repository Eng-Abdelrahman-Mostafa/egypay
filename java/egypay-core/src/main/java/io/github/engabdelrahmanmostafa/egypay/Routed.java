package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.fees.Schedule;
import io.github.engabdelrahmanmostafa.egypay.fx.FxSettings;
import io.github.engabdelrahmanmostafa.egypay.fx.Rate;
import io.github.engabdelrahmanmostafa.egypay.fx.Rates;
import io.github.engabdelrahmanmostafa.egypay.fx.Rounding;
import io.github.engabdelrahmanmostafa.egypay.gateway.Capabilities;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.routing.Context;
import io.github.engabdelrahmanmostafa.egypay.routing.Context.RoutingContext;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.Candidate;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.Decision;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.FxFacts;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.GatewayFact;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.GatewayFacts;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.Limit;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.Plan;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.MergedRules;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.RuleLayer;
import io.github.engabdelrahmanmostafa.egypay.routing.Route.SkippedGateway;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.MoneySpec;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.SurchargeSpec;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentIntent;
import io.github.engabdelrahmanmostafa.egypay.store.Quote;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Routing with rules: the decision taken for an intent, the exchange rates locked for it, and the
 * attempts it starts. With no routing rules anywhere, nothing here runs. With rules, an intent's
 * plan is taken once, stored on the intent, and reused by every later call; the facts of the moment
 * (circuits, credentials, rates) are applied again each time. Rates are locked per intent and
 * currency for EGYPAY_FX_QUOTE_TTL seconds.
 */
final class Routed {
  private Routed() {}

  private record LockedQuote(String currency, long id, String reference) {}

  private record IntentRouting(Plan plan, Decision decision, List<LockedQuote> quotes) {}

  private static LockedQuote quoteFor(IntentRouting r, String currency) {
    for (LockedQuote q : r.quotes()) {
      if (q.currency().equals(currency)) {
        return q;
      }
    }
    return null;
  }

  private static Payments.RoutedColumns columns(
      IntentRouting r, PaymentIntent intent, Candidate candidate) {
    Money base = null;
    Long quoteId = null;
    if (!candidate.currency.equals(intent.amount().currency())) {
      base = intent.amount();
      LockedQuote quote = quoteFor(r, candidate.currency);
      if (quote != null) {
        quoteId = quote.id();
      }
    }
    return new Payments.RoutedColumns(base, quoteId, r.decision().routeRule);
  }

  private static Rate quoteRate(Quote q) {
    try {
      Rate rate =
          Rate.of(
              Money.parseCurrency(q.baseCurrency()),
              Money.parseCurrency(q.presentmentCurrency()),
              q.rate(),
              q.per());
      return new Rate(
          rate.from(), rate.to(), rate.rate(), rate.per(), q.rateDate(), q.rateProvider());
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static final Pattern INTEGER = Pattern.compile("^[+-]?\\d+$");
  private static final BigInteger I64_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final BigInteger I64_MIN = BigInteger.valueOf(Long.MIN_VALUE);

  private static Long clamp64(String text) {
    BigInteger n = new BigInteger(text.startsWith("+") ? text.substring(1) : text);
    return n.compareTo(I64_MAX) > 0 || n.compareTo(I64_MIN) < 0 ? null : n.longValue();
  }

  private static Long specMinor(MoneySpec spec, String code) {
    if (spec == null || !spec.currency().equalsIgnoreCase(code)) {
      return null;
    }
    return INTEGER.matcher(spec.minor()).matches() ? clamp64(spec.minor()) : null;
  }

  /**
   * A surcharge from the rules for gatewayName/method ("" = none) on amount (presentment currency).
   */
  static long ruleSurcharge(Plan plan, String gatewayName, String method, Money amount) {
    long total = 0;
    String code = amount.currency();
    if (plan.surcharge == null) {
      return 0;
    }
    for (SurchargeSpec spec : plan.surcharge) {
      if ((spec.gateway != null && !spec.gateway.equals(gatewayName))
          || (spec.method != null && (method.isEmpty() || !spec.method.equals(method)))
          || (spec.currency != null && !spec.currency.equalsIgnoreCase(code))) {
        continue;
      }
      long part = 0;
      if (spec.bps != null && INTEGER.matcher(spec.bps).matches()) {
        Long bps = clamp64(spec.bps);
        // Half-up on the basis points, like the fee schedule (int64 arithmetic wraps).
        if (bps != null) {
          part = Intents.saturatingAdd(part, (amount.minor() * bps + 5_000L) / 10_000L);
        }
      }
      Long fixed = specMinor(spec.fixed, code);
      if (fixed != null) {
        part = Intents.saturatingAdd(part, fixed);
      }
      Long minimum = specMinor(spec.min, code);
      if (minimum != null) {
        part = Math.max(part, minimum);
      }
      Long maximum = specMinor(spec.max, code);
      if (maximum != null) {
        part = Math.min(part, maximum);
      }
      total = Intents.saturatingAdd(total, Math.max(part, 0));
    }
    return total;
  }

  private static List<String> requestKinds(CheckoutRequest request) {
    List<String> out = new ArrayList<>();
    for (Method m : request.methods()) {
      out.add(m.type());
    }
    return out;
  }

  private static String scopeName(String owner) {
    return owner.equals(Tenancy.CENTRAL_OWNER) ? "central" : "tenant";
  }

  /** A shallow copy of a routing context (its lists and maps copied). */
  static RoutingContext copyContext(RoutingContext c) {
    RoutingContext out = new RoutingContext(c.amount);
    out.methods = new ArrayList<>(c.methods);
    out.countrySignals = c.countrySignals;
    out.countryPrecedence =
        c.countryPrecedence == null ? null : new ArrayList<>(c.countryPrecedence);
    out.customerId = c.customerId;
    out.groups = new ArrayList<>(c.groups);
    out.returning = c.returning;
    out.scope = c.scope;
    out.tenant = new LinkedHashMap<>(c.tenant);
    out.channel = c.channel;
    out.purpose = c.purpose;
    out.onBehalfOf = c.onBehalfOf;
    out.metadata = new LinkedHashMap<>(c.metadata);
    return out;
  }

  /**
   * The routing rule layers for owner from every source: the central ones, and for a tenant its
   * own.
   */
  static List<RuleLayer> ruleLayers(Payments p, Ctx ctx, String owner) {
    List<RulesSource> sources = p.egypay().rulesSources();
    List<String> owners = new ArrayList<>();
    owners.add(Tenancy.CENTRAL_OWNER);
    if (!owner.equals(Tenancy.CENTRAL_OWNER)) {
      owners.add(owner);
    }
    List<RuleLayer> layers = new ArrayList<>();
    for (String layerOwner : owners) {
      for (RulesSource source : sources) {
        Ctx sctx = source.usesStorage() ? p.in(ctx, layerOwner) : ctx;
        layers.addAll(source.rules(sctx, layerOwner));
      }
    }
    return layers;
  }

  static MergedRules routingRules(Payments p, Ctx ctx) {
    return mergedRules(p, ctx, p.owner(ctx));
  }

  static MergedRules mergedRules(Payments p, Ctx ctx, String owner) {
    Merge.MergeResult result = Merge.merge(ruleLayers(p, ctx, owner));
    for (Merge.Diagnostic d : result.diagnostics()) {
      p.egypay().log().warn("egypay routing rules: " + d.message(), Map.of("code", d.code()));
    }
    return result.merged();
  }

  /** What every gateway of owner can do now. */
  static GatewayFacts gatewayFacts(Payments p, Ctx ctx, String owner) {
    Config config = p.egypay().config();
    GatewayFacts facts = Evaluate.newGatewayFacts();
    facts.rates = new ArrayList<>();
    facts.fx = new FxFacts(config.routing.fx.rounding(), config.routing.fx.markupBps());
    facts.countryCurrency = new LinkedHashMap<>();
    EgypaySettings s = p.egypay().ownerSettings(owner, ctx);
    if (s != null) {
      facts.settingsRoute = new ArrayList<>(s.routeOrder().gateways());
    } else if (config.routing.route.isEmpty()) {
      facts.settingsRoute = new ArrayList<>(List.of(config.defaultGateway));
    } else {
      facts.settingsRoute = new ArrayList<>(config.routing.route);
    }
    List<String> names = new ArrayList<>(facts.settingsRoute);
    for (String name : new TreeSet<>(config.drivers.keySet())) {
      if (!names.contains(name)) {
        names.add(name);
      }
    }
    for (String name : names) {
      Driver driver;
      try {
        driver = p.driverFor(owner, name, ctx);
      } catch (RuntimeException e) {
        continue;
      }
      DriverConfig dc = driver.config();
      Capabilities caps = driver.capabilities();
      List<String> allowed = dc.methods() == null ? List.of() : dc.methods();
      List<String> configured = dc.currencies() == null ? List.of() : dc.currencies();
      List<String> stated = caps.currencies().currencies();
      List<String> currencies;
      if (stated == null && configured.isEmpty()) {
        currencies = null;
      } else if (stated == null) {
        currencies = new ArrayList<>(configured);
      } else if (configured.isEmpty()) {
        currencies = new ArrayList<>(stated);
      } else {
        currencies = new ArrayList<>();
        for (String c : stated) {
          if (configured.contains(c)) {
            currencies.add(c);
          }
        }
      }
      Map<String, Limit> limits = new LinkedHashMap<>();
      for (Map.Entry<String, Long> m : caps.currencies().minimums().entrySet()) {
        limits.put(m.getKey(), Evaluate.newLimit(m.getValue(), null));
      }
      // min_minor/max_minor are in the gateway's own currency (limits_currency, else its single
      // configured currency, else EGP).
      Long minMinor = dc.minMinor();
      Long maxMinor = dc.maxMinor();
      if (minMinor != null || maxMinor != null) {
        String currency = "EGP";
        String v = dc.get("limits_currency");
        if (v != null && !v.isEmpty()) {
          currency = v.toUpperCase(Locale.ROOT);
        } else if (configured.size() == 1) {
          currency = configured.get(0);
        }
        Limit limit = Evaluate.newLimit(minMinor, maxMinor);
        Limit existing = limits.get(currency);
        if (existing != null) {
          limit = existing.stricter(limit);
        }
        limits.put(currency, limit);
      }
      List<String> methods = new ArrayList<>();
      for (String m : caps.methods()) {
        if (allowed.isEmpty() || allowed.contains(m)) {
          methods.add(m);
        }
      }
      Map<String, String> granularity = new LinkedHashMap<>();
      for (Map.Entry<String, Long> g : caps.currencies().granularity().entrySet()) {
        granularity.put(g.getKey(), g.getValue().toString());
      }
      GatewayFact fact = Evaluate.newGatewayFact(dc.driver());
      fact.configured = driver.gateway().configKeys().missing(dc).isEmpty();
      fact.enabled = dc.isEnabled();
      fact.circuitOpen = !driver.circuitClosed(ctx);
      fact.methods = methods;
      fact.currencies = currencies;
      fact.methodCurrencies = new LinkedHashMap<>(caps.currencies().methodCurrencies());
      fact.limits = limits;
      fact.granularity = granularity;
      fact.defaultCurrency = null;
      fact.label = dc.label();
      String currency = dc.get("currency");
      if (currency != null && !currency.isEmpty()) {
        fact.defaultCurrency = currency.toUpperCase(Locale.ROOT);
      }
      facts.gateways.put(name, fact);
    }
    return facts;
  }

  private static Plan parsePlan(String text) {
    return Evaluate.planFromValue(JsonCodec.decode(text));
  }

  private static String dateOnly(Instant at) {
    return at.toString().substring(0, 10);
  }

  /**
   * The routing of an open intent: its stored plan (taken now when it has none and the scope has
   * rules), with today's facts and the rates locked for it. Null: no rules.
   */
  private static IntentRouting routingFor(
      Payments p,
      Ctx ctx,
      String owner,
      PaymentIntent intent,
      RoutingContext routingContext,
      List<String> methods) {
    CheckoutRequest template = Intents.intentTemplate(intent);
    Plan plan;
    RoutingContext current;
    if (intent.routingDecision() != null) {
      try {
        plan = parsePlan(intent.routingDecision());
      } catch (RuntimeException e) {
        throw EgypayException.config(
            "intent " + intent.reference() + " routing: " + e.getMessage());
      }
      current = contextFor(routingContext, template, intent);
    } else {
      MergedRules rules = mergedRules(p, ctx, owner);
      if (Merge.mergedRulesIsLegacy(rules)) {
        return null;
      }
      current = contextFor(routingContext, template, intent);
      if (current.scope == null) {
        current.scope = scopeName(owner);
      }
      plan = Evaluate.planFor(rules, current, ctx.now());
      plan = storePlan(p, ctx, owner, intent, plan);
    }
    if (plan.legacy) {
      return null;
    }
    if (!methods.isEmpty()) {
      current.methods = new ArrayList<>(methods);
    }
    GatewayFacts facts = gatewayFacts(p, ctx, owner);
    List<LockedQuote> quotes = lockRates(p, ctx, owner, intent, plan, facts);
    Decision decision = Evaluate.refilter(plan, current, facts);
    setQuote(decision.candidates, quotes);
    setQuote(decision.dropped, quotes);
    return new IntentRouting(plan, decision, quotes);
  }

  private static RoutingContext contextFor(
      RoutingContext given, CheckoutRequest template, PaymentIntent intent) {
    RoutingContext c = given != null ? copyContext(given) : Context.contextFromRequest(template);
    c.amount = intent.amount();
    return c;
  }

  private static void setQuote(List<Candidate> candidates, List<LockedQuote> quotes) {
    for (Candidate candidate : candidates) {
      if (candidate.rate == null) {
        continue;
      }
      for (LockedQuote q : quotes) {
        if (q.currency().equals(candidate.currency)) {
          candidate.quote = q.reference();
          break;
        }
      }
    }
  }

  /** Store plan on the intent unless another request stored one first (that one wins). */
  private static Plan storePlan(
      Payments p, Ctx ctx, String owner, PaymentIntent intent, Plan plan) {
    String text = JsonCodec.encode(Evaluate.planJson(plan), false);
    String contextText = JsonCodec.encode(plan.context);
    PaymentIntent stored =
        io.github.engabdelrahmanmostafa.egypay.store.Intents.storePlan(
            p.in(ctx, owner),
            intent.id(),
            text,
            plan.rulesHash,
            plan.country == null ? null : plan.country.value,
            contextText);
    if (stored == null || stored.routingDecision() == null) {
      return plan;
    }
    try {
      return parsePlan(stored.routingDecision());
    } catch (RuntimeException e) {
      throw EgypayException.config("intent routing: " + e.getMessage());
    }
  }

  private static List<String> wantedCurrencies(Plan plan, GatewayFacts facts) {
    List<String> wanted = new ArrayList<>(Evaluate.planFixedCurrencies(plan));
    if (plan.country != null && plan.country.value != null) {
      String local = Evaluate.gatewayFactsLocalCurrency(facts, plan.country.value);
      if (local != null && !wanted.contains(local)) {
        wanted.add(local);
        Collections.sort(wanted);
      }
    }
    return wanted;
  }

  /**
   * Lock (or reuse) a rate from the intent's currency to every currency the plan may present in.
   */
  private static List<LockedQuote> lockRates(
      Payments p, Ctx ctx, String owner, PaymentIntent intent, Plan plan, GatewayFacts facts) {
    String base = intent.amount().currency();
    List<String> wanted = new ArrayList<>();
    for (String c : wantedCurrencies(plan, facts)) {
      if (!c.equals(base)) {
        wanted.add(c);
      }
    }
    List<LockedQuote> out = new ArrayList<>();
    if (wanted.isEmpty()) {
      return out;
    }
    Rates rates = p.egypay().rates();
    FxSettings settings = p.egypay().config().routing.fx;
    Ctx sctx = p.in(ctx, owner);
    Instant at = ctx.now();
    String today = dateOnly(at);
    for (String currency : wanted) {
      String to;
      try {
        to = Money.parseCurrency(currency);
      } catch (RuntimeException e) {
        continue;
      }
      Quote latest =
          io.github.engabdelrahmanmostafa.egypay.store.Intents.latestQuote(
              sctx, owner, intent.id(), currency);
      if (latest != null && latest.expiresAt().isAfter(at)) {
        Rate rate = quoteRate(latest);
        if (rate != null) {
          facts.rates.add(rate);
          out.add(new LockedQuote(currency, latest.id(), latest.reference()));
          continue;
        }
      }
      Rate rate = rates.rate(ctx, base, to, today);
      if (rate == null) {
        continue;
      }
      long generation = latest != null ? latest.generation() + 1 : 1;
      long markup = plan.markupBps != null ? plan.markupBps : settings.markupBps();
      Rounding rounding = settings.rounding() == null ? Rounding.HALF_UP : settings.rounding();
      // A concurrent request may insert the same generation first: its quote wins.
      Quote quote =
          io.github.engabdelrahmanmostafa.egypay.store.Intents.insertQuote(
              sctx,
              new Quote(
                  0,
                  owner,
                  "fxq_" + CheckoutRequest.newReference().substring(4),
                  intent.id(),
                  generation,
                  intent.amount().minor(),
                  base,
                  currency,
                  rate.rate(),
                  rate.per(),
                  rate.on(),
                  rate.provider(),
                  rounding.wire(),
                  markup,
                  at.plusSeconds(Math.max(settings.quoteTtlSeconds(), 60))));
      if (quote != null) {
        Rate stored = quoteRate(quote);
        if (stored != null) {
          facts.rates.add(stored);
          out.add(new LockedQuote(currency, quote.id(), quote.reference()));
        }
      }
    }
    return out;
  }

  static Decision decision(Payments p, String intentReference, Ctx ctx) {
    PaymentIntent intent = Intents.intentOrFail(p, ctx, intentReference);
    IntentRouting r = routingFor(p, ctx, p.owner(ctx), intent, null, List.of());
    return r == null ? null : r.decision();
  }

  static Decision refreshDecision(
      Payments p, String intentReference, RoutingContext routingContext, Ctx ctx) {
    PaymentIntent intent = Intents.intentOrFail(p, ctx, intentReference);
    Intents.requireOpen(intent);
    String owner = p.owner(ctx);
    // An attempt without a page (being created, or timed out) blocks any change.
    Intents.reusableAttempt(p, ctx, owner, intent, "", null);
    Map<String, Object> clear = new java.util.HashMap<>();
    clear.put("routing_decision", null);
    clear.put("rules_hash", null);
    io.github.engabdelrahmanmostafa.egypay.store.Intents.updateIntent(
        p.in(ctx, owner), intent.id(), clear);
    intent = Intents.intentOrFail(p, ctx, intentReference);
    IntentRouting r = routingFor(p, ctx, owner, intent, routingContext, List.of());
    return r == null ? null : r.decision();
  }

  static Decision simulate(Payments p, RoutingContext routingContext, Ctx ctx) {
    String owner = p.owner(ctx);
    MergedRules rules = mergedRules(p, ctx, owner);
    RoutingContext c = copyContext(routingContext);
    if (c.scope == null) {
      c.scope = scopeName(owner);
    }
    Plan plan = Evaluate.planFor(rules, c, ctx.now(), new Evaluate.EvaluateOptions(true));
    GatewayFacts facts = gatewayFacts(p, ctx, owner);
    Rates rates = p.egypay().rates();
    String today = dateOnly(ctx.now());
    for (String currency : wantedCurrencies(plan, facts)) {
      String to;
      try {
        to = Money.parseCurrency(currency);
      } catch (RuntimeException e) {
        continue;
      }
      if (to.equals(c.amount.currency())) {
        continue;
      }
      Rate rate = rates.rate(ctx, c.amount.currency(), to, today);
      if (rate != null) {
        facts.rates.add(rate);
      }
    }
    return Evaluate.refilter(plan, c, facts);
  }

  private static PaymentIntent reloadIntent(
      Payments p, Ctx ctx, String owner, PaymentIntent intent) {
    PaymentIntent found =
        io.github.engabdelrahmanmostafa.egypay.store.Intents.findIntentId(
            p.in(ctx, owner), intent.id());
    return found == null ? intent : found;
  }

  /** The rules path of a routed checkout; null when the scope has no rules. */
  static StartedPayment checkoutByRules(
      Payments p,
      Ctx ctx,
      String owner,
      PaymentIntent intent,
      CheckoutRequest request,
      RoutingContext routingContext) {
    IntentRouting r = routingFor(p, ctx, owner, intent, routingContext, requestKinds(request));
    if (r == null) {
      return null;
    }
    CheckoutRequest template = Intents.intentTemplate(intent);
    template.methods(new ArrayList<>(request.methods()));
    List<SkippedGateway> skipped = new ArrayList<>();
    RuntimeException lastError = null;
    for (Candidate candidate : Evaluate.decisionRoute(r.decision())) {
      CheckoutRequest attempt = template.copy();
      attempt.reference(CheckoutRequest.newReference());
      Money amount = candidate.amount != null ? candidate.amount : intent.amount();
      long extra = ruleSurcharge(r.plan(), candidate.gateway, "", amount);
      attempt.amount(new Money(Intents.saturatingAdd(amount.minor(), extra), amount.currency()));
      if (extra > 0) {
        attempt.metadata().put("egypay_surcharge_minor", extra);
      }
      if (r.decision().routeRule != null) {
        attempt.metadata().put("egypay_routing_rule", r.decision().routeRule);
      }
      String reference = attempt.reference();
      StartedPayment started;
      try {
        started =
            p.startAttempt(
                ctx,
                owner,
                candidate.gateway,
                attempt,
                intent,
                null,
                columns(r, intent, candidate));
      } catch (RuntimeException error) {
        if (!Intents.allowsFailover(error)) {
          throw error;
        }
        p.egypay()
            .log()
            .warn(
                "egypay routed past a gateway",
                Map.of("gateway", candidate.gateway, "error", String.valueOf(error.getMessage())));
        skipped.add(Intents.skippedGateway(p, ctx, owner, candidate.gateway, reference, error));
        lastError = error;
        continue;
      }
      return started.withIntent(reloadIntent(p, ctx, owner, intent), skipped);
    }
    throw lastError != null ? lastError : EgypayException.noGateway();
  }

  /** The rules path of execute: the chosen gateway must be in the decision. */
  static StartedPayment executeByRules(
      Payments p,
      Ctx ctx,
      String owner,
      PaymentIntent intent,
      CheckoutRequest request,
      String gatewayName,
      String method) {
    IntentRouting r =
        routingFor(p, ctx, owner, intent, null, method.isEmpty() ? List.of() : List.of(method));
    if (r == null) {
      return null;
    }
    if (r.plan().deny.containsKey(gatewayName)) {
      throw EgypayException.notAllowed(
          gatewayName, "denied by rule " + r.plan().deny.get(gatewayName));
    }
    if (r.plan().allowOnly != null && !r.plan().allowOnly.contains(gatewayName)) {
      throw EgypayException.notAllowed(gatewayName, "not in the rules' allow-list");
    }
    Candidate candidate = Evaluate.decisionCandidate(r.decision(), gatewayName);
    if (candidate == null) {
      for (Candidate dropped : r.decision().dropped) {
        if (dropped.gateway.equals(gatewayName)) {
          throw EgypayException.unavailable(
              gatewayName, dropped.reason == null ? "" : dropped.reason);
        }
      }
      throw EgypayException.notAllowed(gatewayName, "not offered for this intent");
    }
    Money amount = candidate.amount != null ? candidate.amount : intent.amount();
    long extra =
        Intents.saturatingAdd(
            p.egypay().fees().surchargeFor(gatewayName, amount, method).minor(),
            ruleSurcharge(r.plan(), gatewayName, method, amount));
    request.amount(new Money(Intents.saturatingAdd(amount.minor(), extra), amount.currency()));
    if (extra > 0) {
      request.metadata().put("egypay_surcharge_minor", extra);
    }
    if (r.decision().routeRule != null) {
      request.metadata().put("egypay_routing_rule", r.decision().routeRule);
    }
    StartedPayment started =
        p.startAttempt(
            ctx, owner, gatewayName, request, intent, null, columns(r, intent, candidate));
    return started.withIntent(reloadIntent(p, ctx, owner, intent));
  }

  /** The picker rows of the rules path; null when the scope has no rules. */
  static List<Intents.GatewayOption> optionsByRules(
      Payments p, Ctx ctx, String owner, PaymentIntent intent) {
    IntentRouting r = routingFor(p, ctx, owner, intent, null, List.of());
    if (r == null) {
      return null;
    }
    Schedule schedule = p.egypay().fees();
    List<Intents.GatewayOption> out = new ArrayList<>();
    boolean open = intent.status().equals("open");
    List<Candidate> all = new ArrayList<>(r.decision().candidates);
    all.addAll(r.decision().dropped);
    for (Candidate candidate : all) {
      if ("not_configured".equals(candidate.reason)) {
        continue;
      }
      Driver driver;
      try {
        driver = p.driverFor(owner, candidate.gateway, ctx);
      } catch (RuntimeException e) {
        continue;
      }
      DriverConfig config = driver.config();
      Money amount = candidate.amount != null ? candidate.amount : intent.amount();
      List<String> methods =
          !candidate.methods.isEmpty()
              ? candidate.methods
              : new ArrayList<>(driver.capabilities().methods());
      for (String method : methods) {
        long extra =
            Intents.saturatingAdd(
                schedule.surchargeFor(candidate.gateway, amount, method).minor(),
                ruleSurcharge(r.plan(), candidate.gateway, method, amount));
        Money total = new Money(Intents.saturatingAdd(amount.minor(), extra), amount.currency());
        String reason = candidate.reason;
        if (reason == null && !open) {
          reason = "the intent is " + intent.status();
        }
        out.add(
            new Intents.GatewayOption(
                candidate.gateway,
                config.driver(),
                candidate.label != null ? candidate.label : config.label(),
                config.logo(),
                method,
                total,
                new Money(extra, amount.currency()),
                schedule.quote(candidate.gateway, total, method, false),
                null,
                null,
                candidate.available && open,
                reason,
                null,
                null,
                null,
                amount.currency().equals(intent.amount().currency()) ? null : intent.amount(),
                candidate.rate,
                candidate.role));
      }
    }
    return out;
  }

  /** The JSON of a redacted value, for traces. */
  static Json json(Object value) {
    return Json.of(value);
  }
}
