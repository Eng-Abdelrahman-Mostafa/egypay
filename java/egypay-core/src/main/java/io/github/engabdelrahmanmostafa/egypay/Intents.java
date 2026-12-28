package io.github.engabdelrahmanmostafa.egypay;

import static io.github.engabdelrahmanmostafa.egypay.store.Intents.claimIntentPaid;
import static io.github.engabdelrahmanmostafa.egypay.store.Intents.findIntent;
import static io.github.engabdelrahmanmostafa.egypay.store.Intents.findIntentByKey;
import static io.github.engabdelrahmanmostafa.egypay.store.Intents.findIntentId;
import static io.github.engabdelrahmanmostafa.egypay.store.Intents.insertIntent;
import static io.github.engabdelrahmanmostafa.egypay.store.Intents.intentAttempts;
import static io.github.engabdelrahmanmostafa.egypay.store.Intents.lockIntent;
import static io.github.engabdelrahmanmostafa.egypay.store.Intents.setRefundBase;
import static io.github.engabdelrahmanmostafa.egypay.store.Intents.updateIntent;

import io.github.engabdelrahmanmostafa.egypay.fees.Breakdown;
import io.github.engabdelrahmanmostafa.egypay.fees.Schedule;
import io.github.engabdelrahmanmostafa.egypay.fx.Fx;
import io.github.engabdelrahmanmostafa.egypay.fx.FxException;
import io.github.engabdelrahmanmostafa.egypay.fx.Rate;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.ProviderMethod;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;
import io.github.engabdelrahmanmostafa.egypay.routing.Context.RoutingContext;
import io.github.engabdelrahmanmostafa.egypay.routing.Route;
import io.github.engabdelrahmanmostafa.egypay.routing.Route.SkippedGateway;
import io.github.engabdelrahmanmostafa.egypay.store.NewIntent;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentIntent;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentRefund;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Payment intents: what is to be paid, before (and across) gateways. Three ways to collect one:
 * routed ({@link Payments#checkoutRouted}), the picker ({@link Payments#createIntent}, {@link
 * Payments#options}, {@link Payments#execute}) and the two-step payment page. Every attempt is a
 * payment of its own; the first paid attempt pays the intent, a later paid attempt is flagged
 * needs_review (the customer paid twice).
 */
public final class Intents {
  private Intents() {}

  /**
   * The customer's choice in the picker: a gateway, optionally a method, and options for the
   * attempt.
   */
  public record Selection(String gateway, Method method, Json.Obj options) {
    /** Choose gateway. */
    public static Selection of(String gateway) {
      return new Selection(gateway, null, Json.obj());
    }

    /** Choose a method. */
    public Selection withMethod(Method m) {
      return new Selection(gateway, m, options);
    }

    /** Add an option for the attempt. */
    public Selection withOption(String key, Object value) {
      Json.Obj next = options.copy();
      next.put(key, value);
      return new Selection(gateway, method, next);
    }
  }

  /**
   * One gateway × method the picker offers for an intent: what the customer pays (total), the
   * surcharge, the fees on the total, the configured limits, whether it can be chosen now (reason
   * says why not), the provider's own method when it lists them, the intent's amount when the total
   * is in another currency (baseAmount), the rate used, and route or picker_only (rules only).
   */
  public record GatewayOption(
      String gateway,
      String driver,
      String label,
      String logo,
      String method,
      Money total,
      Money surcharge,
      Breakdown fees,
      Money min,
      Money max,
      boolean available,
      String reason,
      Method providerMethod,
      Money providerCharge,
      String providerLabel,
      Money baseAmount,
      Rate rate,
      String role)
      implements JsonEncodable {
    @Override
    public Json toJson() {
      Json.Obj o =
          Json.obj(
              "gateway", gateway,
              "driver", driver,
              "label", label,
              "logo", logo,
              "method", method,
              "total", total,
              "surcharge", surcharge,
              "fees", fees,
              "min", min == null ? Json.NULL : Json.of(min),
              "max", max == null ? Json.NULL : Json.of(max),
              "available", available,
              "reason", reason == null ? Json.NULL : Json.str(reason),
              "provider_method", providerMethod == null ? Json.NULL : Json.of(providerMethod),
              "provider_charge", providerCharge == null ? Json.NULL : Json.of(providerCharge),
              "provider_label", providerLabel == null ? Json.NULL : Json.str(providerLabel));
      if (baseAmount != null) {
        o.put("base_amount", baseAmount);
      }
      if (rate != null) {
        o.put("rate", rate);
      }
      if (role != null) {
        o.put("role", role);
      }
      return o;
    }
  }

  private static String intentFingerprint(CheckoutRequest request) {
    return Payments.sha256(
        "intent|" + request.amount().minor() + "|" + request.amount().currency());
  }

  /** Whether a failure proves the provider holds nothing (routing may move on). */
  static boolean allowsFailover(Throwable error) {
    return error instanceof EgypayException e && e.allowsFailover();
  }

  private static String methodKind(Method method) {
    return method == null ? "default" : method.type();
  }

  static PaymentIntent createIntent(Payments p, CheckoutRequest request, Ctx ctx) {
    return openIntent(p, ctx, p.owner(ctx), request);
  }

  private static PaymentIntent openIntent(
      Payments p, Ctx ctx, String owner, CheckoutRequest request) {
    request.validate();
    String tenant = owner;
    Ctx sctx = p.in(ctx, owner);
    String fingerprint = intentFingerprint(request);
    if (request.idempotencyKey() != null) {
      PaymentIntent existing = findIntentByKey(sctx, tenant, request.idempotencyKey());
      if (existing != null) {
        if (existing.fingerprint() == null || !existing.fingerprint().equals(fingerprint)) {
          throw EgypayException.idempotencyConflict(request.idempotencyKey());
        }
        return existing;
      }
    }
    String beneficiary = "";
    if (request.onBehalfOf() != null) {
      p.requireTenant(ctx, owner, request.onBehalfOf());
      beneficiary = request.onBehalfOf();
    }
    String reference = "pi_" + CheckoutRequest.newReference().substring(4);
    CheckoutRequest template = request.copy();
    template.reference("");
    template.idempotencyKey(null);
    PaymentIntent intent =
        insertIntent(
            sctx,
            new NewIntent(reference, request.amount())
                .tenantId(tenant)
                .idempotencyKey(request.idempotencyKey())
                .fingerprint(fingerprint)
                .description(request.description())
                .customer(request.customer() == null ? Json.NULL : Json.of(request.customer()))
                .items(Json.of(request.items()))
                .metadata(request.metadata())
                .template(template.toJson())
                .beneficiaryId(beneficiary));
    if (intent != null) {
      return intent;
    }
    // Lost a race on the idempotency key.
    String key = request.idempotencyKey() == null ? "" : request.idempotencyKey();
    PaymentIntent existing = findIntentByKey(sctx, tenant, key);
    if (existing == null) {
      throw EgypayException.idempotencyConflict(key);
    }
    return existing;
  }

  static PaymentIntent findScopeIntent(Payments p, String reference, Ctx ctx) {
    String owner = p.owner(ctx);
    return findIntent(p.in(ctx, owner), owner, reference);
  }

  static PaymentIntent intentOrFail(Payments p, Ctx ctx, String reference) {
    PaymentIntent intent = findScopeIntent(p, reference, ctx);
    if (intent == null) {
      throw EgypayException.notFound("payment intent `" + reference + "`");
    }
    return intent;
  }

  static List<PaymentTransaction> attempts(Payments p, String intentReference, Ctx ctx) {
    PaymentIntent intent = intentOrFail(p, ctx, intentReference);
    return intentAttempts(p.in(ctx, p.owner(ctx)), intent.id());
  }

  static PaymentIntent cancelIntent(Payments p, String intentReference, Ctx ctx) {
    PaymentIntent intent = intentOrFail(p, ctx, intentReference);
    Ctx sctx = p.in(ctx, p.owner(ctx));
    Store.run(
        sctx,
        () -> {
          PaymentIntent current = lockIntent(sctx, intent.id());
          if (current.status().equals("paid")) {
            throw EgypayException.invalidState(current.reference(), "paid", "cancelled");
          }
          updateIntent(sctx, intent.id(), Store.values("status", "cancelled"));
        });
    return intentOrFail(p, ctx, intentReference);
  }

  /**
   * The checkout request every attempt of intent starts from: a new reference, no idempotency key,
   * the intent's amount.
   */
  static CheckoutRequest intentTemplate(PaymentIntent intent) {
    CheckoutRequest request;
    try {
      request = CheckoutRequest.parse(JsonCodec.decode(intent.template()));
    } catch (RuntimeException e) {
      throw EgypayException.config("intent " + intent.reference() + ": " + e.getMessage());
    }
    request.reference(CheckoutRequest.newReference());
    request.idempotencyKey(null);
    request.amount(intent.amount());
    if (request.metadata() == null) {
      request.metadata(Json.obj());
    }
    if (request.options() == null) {
      request.options(Json.obj());
    }
    return request;
  }

  /** Refuse an intent that is not open. */
  static void requireOpen(PaymentIntent intent) {
    if (!intent.isOpen()) {
      throw EgypayException.invalidState(intent.reference(), intent.status(), "paid again");
    }
  }

  private static boolean isOpenAttempt(PaymentTransaction a) {
    return a.status() == Status.PENDING || a.status() == Status.REQUIRES_ACTION;
  }

  /**
   * An attempt of intent that is still open and can be shown again (same gateway and method, a page
   * or code the customer can still use). gatewayName null (or "") and method null match any.
   */
  static StartedPayment reusableAttempt(
      Payments p, Ctx ctx, String owner, PaymentIntent intent, String gatewayName, String method) {
    List<PaymentTransaction> list = intentAttempts(p.in(ctx, owner), intent.id());
    // An attempt still open without a page or code is being created, or its outcome is unknown (a
    // timeout): the provider may hold a payment, so no other attempt starts until reconciliation
    // settles it.
    for (PaymentTransaction a : list) {
      if (isOpenAttempt(a) && a.action() == null) {
        String status =
            a.lastError() != null ? "awaiting the provider's confirmation" : "being created";
        throw EgypayException.invalidState(
            a.reference(), status, "followed by another attempt of " + intent.reference());
      }
    }
    for (int i = list.size() - 1; i >= 0; i--) {
      PaymentTransaction a = list.get(i);
      if (!isOpenAttempt(a) || a.action() == null) {
        continue;
      }
      if (gatewayName != null && !a.provider().equals(gatewayName)) {
        continue;
      }
      if (method != null && !methodKind(a.method()).equals(method)) {
        continue;
      }
      return Payments.startedFrom(a, a.action(), true).withIntent(intent);
    }
    return null;
  }

  static StartedPayment checkoutRouted(Payments p, CheckoutRequest request, Route route, Ctx ctx) {
    return routedCheckout(p, ctx, request, route, null);
  }

  static StartedPayment checkoutRoutedWith(
      Payments p, CheckoutRequest request, RoutingContext context, Ctx ctx) {
    return routedCheckout(p, ctx, request, null, context);
  }

  private static StartedPayment routedCheckout(
      Payments p, Ctx ctx, CheckoutRequest request, Route route, RoutingContext routingContext) {
    String owner = p.owner(ctx);
    PaymentIntent intent = openIntent(p, ctx, owner, request);
    requireOpen(intent);
    StartedPayment reused = reusableAttempt(p, ctx, owner, intent, null, null);
    if (reused != null) {
      return reused;
    }
    // An explicit route is 0.2 routing; without one, the scope's rules decide when it has any.
    if (route == null || route.isEmpty()) {
      StartedPayment started =
          Routed.checkoutByRules(p, ctx, owner, intent, request, routingContext);
      if (started != null) {
        return started;
      }
    }
    Route chosen = route != null && !route.isEmpty() ? route : settingsRoute(p, ctx, owner);
    CheckoutRequest template = intentTemplate(intent);
    template.methods(new ArrayList<>(request.methods()));
    List<SkippedGateway> skipped = new ArrayList<>();
    RuntimeException lastError = null;
    for (String name : chosen.gateways()) {
      CheckoutRequest attempt = template.copy();
      attempt.reference(CheckoutRequest.newReference());
      String reference = attempt.reference();
      StartedPayment started;
      try {
        started = p.startAttempt(ctx, owner, name, attempt, intent, null, null);
      } catch (RuntimeException error) {
        if (!allowsFailover(error)) {
          throw error;
        }
        p.egypay()
            .log()
            .warn(
                "egypay routed past a gateway",
                Map.of("gateway", name, "error", String.valueOf(error.getMessage())));
        skipped.add(skippedGateway(p, ctx, owner, name, reference, error));
        lastError = error;
        continue;
      }
      return started.withIntent(intent, skipped);
    }
    throw lastError != null
        ? lastError
        : EgypayException.unavailable("route", "the route names no gateway");
  }

  /**
   * The gateway a routed checkout passed over (with its attempt's reference when one was stored).
   */
  static SkippedGateway skippedGateway(
      Payments p, Ctx ctx, String owner, String name, String reference, Throwable cause) {
    PaymentTransaction stored = Store.find(p.in(ctx, owner), owner, reference);
    return new SkippedGateway(
        name, String.valueOf(cause.getMessage()), stored != null ? reference : null);
  }

  /** The owner's route setting, else EGYPAY_ROUTE, else the default gateway. */
  static Route settingsRoute(Payments p, Ctx ctx, String owner) {
    EgypaySettings s = p.egypay().ownerSettings(owner, ctx);
    if (s != null) {
      return s.routeOrder();
    }
    Config config = p.egypay().config();
    if (config.routing.route.isEmpty()) {
      return Route.newRoute(config.defaultGateway);
    }
    return Route.newRoute(config.routing.route.toArray(String[]::new));
  }

  private static EgypayException check(Runnable fn) {
    try {
      fn.run();
      return null;
    } catch (EgypayException e) {
      return e;
    }
  }

  static List<GatewayOption> options(Payments p, String intentReference, Ctx ctx) {
    PaymentIntent intent = intentOrFail(p, ctx, intentReference);
    String owner = p.owner(ctx);
    List<GatewayOption> byRules = Routed.optionsByRules(p, ctx, owner, intent);
    if (byRules != null) {
      return byRules;
    }
    EgypaySettings s = p.egypay().ownerSettings(owner, ctx);
    Config config = p.egypay().config();
    List<String> names =
        s != null
            ? new ArrayList<>(s.routeOrder().gateways())
            : new ArrayList<>(config.routing.route);
    for (String name : new TreeSet<>(config.drivers.keySet())) {
      if (!names.contains(name)) {
        names.add(name);
      }
    }
    Schedule schedule = p.egypay().fees();
    List<GatewayOption> out = new ArrayList<>();
    for (String name : names) {
      Driver driver;
      try {
        driver = p.driverFor(owner, name, ctx);
      } catch (RuntimeException e) {
        continue;
      }
      DriverConfig dc = driver.config();
      // A gateway without this owner's credentials isn't an option at all.
      if (!driver.gateway().configKeys().missing(dc).isEmpty()) {
        continue;
      }
      List<String> allowed = dc.methods() == null ? List.of() : dc.methods();
      // A provider that lists its own methods (with its own customer charges) for this amount is
      // asked; when it can't answer, the static method list stands.
      boolean closed = driver.circuitClosed(ctx);
      List<ProviderMethod> listed = List.of();
      if (closed) {
        try {
          listed = driver.gateway().providerMethods(ctx, dc, intent.amount());
          if (listed == null) {
            listed = List.of();
          }
        } catch (RuntimeException e) {
          p.egypay()
              .log()
              .warn(
                  "egypay provider method list failed",
                  Map.of("gateway", name, "error", String.valueOf(e.getMessage())));
          listed = List.of();
        }
      }
      List<Map.Entry<String, ProviderMethod>> rows = new ArrayList<>();
      if (listed.isEmpty()) {
        for (String method : driver.capabilities().methods()) {
          if (allowed.isEmpty() || allowed.contains(method)) {
            rows.add(new java.util.AbstractMap.SimpleEntry<>(method, null));
          }
        }
      } else {
        for (ProviderMethod l : listed) {
          if (allowed.isEmpty() || allowed.contains(l.method().type())) {
            rows.add(new java.util.AbstractMap.SimpleEntry<>(l.method().type(), l));
          }
        }
      }
      String currency = intent.amount().currency();
      for (Map.Entry<String, ProviderMethod> r : rows) {
        String method = r.getKey();
        Money surcharge = schedule.surchargeFor(name, intent.amount(), method);
        Money total =
            new Money(saturatingAdd(intent.amount().minor(), surcharge.minor()), currency);
        EgypayException problem =
            check(() -> Driver.availability(driver, total, List.of(method), true));
        if (problem == null && !closed) {
          problem = EgypayException.circuitOpen(name);
        }
        boolean open = intent.isOpen();
        Long minMinor = dc.minMinor();
        Long maxMinor = dc.maxMinor();
        Method providerMethod = null;
        String providerLabel = null;
        Money providerCharge = null;
        ProviderMethod l = r.getValue();
        if (l != null) {
          providerMethod = l.method();
          providerLabel = l.label();
          if (l.total() != null && l.total().currency().equals(currency)) {
            long charge = l.total().minor() - intent.amount().minor();
            providerCharge = new Money(Math.max(charge, 0), currency);
          }
        }
        out.add(
            new GatewayOption(
                name,
                dc.driver(),
                dc.label(),
                dc.logo(),
                method,
                total,
                surcharge,
                schedule.quote(name, total, method, false),
                minMinor == null ? null : new Money(minMinor, currency),
                maxMinor == null ? null : new Money(maxMinor, currency),
                problem == null && open,
                problem != null
                    ? problem.getMessage()
                    : !open ? "the intent is " + intent.status() : null,
                providerMethod,
                providerCharge,
                providerLabel,
                null,
                null,
                null));
      }
    }
    return out;
  }

  /** a + b, saturating at the int64 bounds. */
  static long saturatingAdd(long a, long b) {
    long sum = a + b;
    if (((a ^ sum) & (b ^ sum)) < 0) {
      return a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
    }
    return sum;
  }

  static StartedPayment execute(Payments p, String intentReference, Selection selection, Ctx ctx) {
    PaymentIntent intent = intentOrFail(p, ctx, intentReference);
    requireOpen(intent);
    String owner = p.owner(ctx);
    String kind = methodKind(selection.method());
    StartedPayment reused = reusableAttempt(p, ctx, owner, intent, selection.gateway(), kind);
    if (reused != null) {
      return reused;
    }
    CheckoutRequest request = intentTemplate(intent);
    if (selection.method() != null) {
      request.methods(new ArrayList<>(List.of(selection.method())));
    }
    selection.options().forEach((k, v) -> request.options().put(k, v));
    String chosen = selection.method() != null ? selection.method().type() : "";
    StartedPayment byRules =
        Routed.executeByRules(p, ctx, owner, intent, request.copy(), selection.gateway(), chosen);
    if (byRules != null) {
      return byRules;
    }
    Money extra = p.egypay().fees().surchargeFor(selection.gateway(), intent.amount(), chosen);
    if (extra.minor() > 0) {
      request.amount(
          new Money(
              saturatingAdd(intent.amount().minor(), extra.minor()), intent.amount().currency()));
      request.metadata().put("egypay_surcharge_minor", extra.minor());
    }
    StartedPayment started =
        p.startAttempt(ctx, owner, selection.gateway(), request, intent, null, null);
    return started.withIntent(intent);
  }

  /**
   * Whether an attempt may ask its provider to complete: not when another attempt of its intent
   * already won, or another live attempt claimed a completion. Call it inside the transaction that
   * claims.
   */
  static boolean intentAllowsCompletion(Ctx ctx, PaymentTransaction payment) {
    if (payment.intentId() == null) {
      return true;
    }
    // The payment's row first, then the intent's: the order a status report takes them in, so a
    // completion claim and a settlement of the same attempt never wait on each other.
    Store.lock(ctx, payment.id());
    PaymentIntent intent = lockIntent(ctx, payment.intentId());
    if (intent.paidTransactionId() != null && intent.paidTransactionId() != payment.id()) {
      return false;
    }
    for (PaymentTransaction other : intentAttempts(ctx, payment.intentId())) {
      if (other.id() != payment.id()
          && other.completionRequestedAt() != null
          && other.status() != Status.FAILED
          && other.status() != Status.EXPIRED
          && other.status() != Status.CANCELLED) {
        return false;
      }
    }
    return true;
  }

  private static String plannedCountry(String decision) {
    Json plan;
    try {
      plan = JsonCodec.decode(decision);
    } catch (RuntimeException e) {
      return null;
    }
    if (!(plan instanceof Json.Obj o)
        || !(o.get("country_sensitive") instanceof Json.Bool b)
        || !b.value()) {
      return null;
    }
    if (!(o.get("country") instanceof Json.Obj country)) {
      return null;
    }
    return country.get("value") instanceof Json.Str s ? s.value() : null;
  }

  /**
   * The review reason of a status report for an attempt of an intent: a payer from another country
   * than the one the route was chosen for, and a second paid attempt. Runs under the payment's row
   * lock.
   */
  static String intentReview(
      Ctx ctx,
      PaymentTransaction current,
      Update u,
      boolean transition,
      Status target,
      String review) {
    if (current.intentId() == null) {
      return review;
    }
    StringBuilder out = new StringBuilder(review);
    String reported = u.payerCountry == null ? "" : Payments.normalizeCountry(u.payerCountry);
    String paidFrom = "";
    if (transition && target == Status.PAID) {
      paidFrom = reported;
      if (paidFrom.isEmpty() && current.payerCountry() != null) {
        paidFrom = current.payerCountry();
      }
    } else if (!transition && current.status().isPaid() && current.payerCountry() == null) {
      paidFrom = reported;
    }
    if (!paidFrom.isEmpty()) {
      PaymentIntent intent = findIntentId(ctx, current.intentId());
      if (intent != null && intent.routingDecision() != null) {
        String routed = plannedCountry(intent.routingDecision());
        if (routed != null && !routed.equals(paidFrom)) {
          join(out, "country_mismatch: routed " + routed + ", card " + paidFrom);
        }
      }
    }
    if (transition && target == Status.PAID) {
      PaymentIntent intent = lockIntent(ctx, current.intentId());
      boolean won =
          intent.paidTransactionId() != null
              ? intent.paidTransactionId() == current.id()
              : claimIntentPaid(ctx, intent.id(), current.id());
      if (!won) {
        join(
            out,
            "intent "
                + intent.reference()
                + " was already paid by another attempt: the customer paid twice");
      }
    }
    return out.toString();
  }

  private static void join(StringBuilder review, String reason) {
    if (review.length() > 0) {
      review.append("; ");
    }
    review.append(reason);
  }

  static PaymentRefund refundInBase(
      Payments p, String reference, Money baseAmount, RefundRequest request, Ctx ctx) {
    PaymentTransaction payment = p.findOrFail(reference, ctx);
    if (payment.baseAmount() == null) {
      return p.refund(
          reference,
          new RefundRequest(baseAmount, request.reason(), request.refundReference()),
          ctx);
    }
    Ctx sctx = p.in(ctx, payment.tenantId());
    long baseBefore = 0;
    long presentmentBefore = 0;
    for (PaymentRefund refund : Store.refundsOf(sctx, payment.id())) {
      if (refund.status().equals("failed")
          || refund.refundReference().equals(request.refundReference())) {
        continue;
      }
      if (refund.baseAmountMinor() != null) {
        baseBefore += refund.baseAmountMinor();
      }
      presentmentBefore += refund.amountMinor();
    }
    Money amount;
    try {
      amount =
          Fx.refundShare(
              payment.baseAmount(),
              payment.amount(),
              baseAmount,
              new Money(baseBefore, payment.baseAmount().currency()),
              new Money(presentmentBefore, payment.amount().currency()));
    } catch (FxException e) {
      throw e.gateway();
    }
    PaymentRefund refund =
        p.refund(
            reference, new RefundRequest(amount, request.reason(), request.refundReference()), ctx);
    setRefundBase(sctx, refund.id(), baseAmount.minor());
    return Store.refundsOf(sctx, payment.id()).stream()
        .filter(r -> r.id() == refund.id())
        .findFirst()
        .orElse(refund);
  }

  static byte[] utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }
}
