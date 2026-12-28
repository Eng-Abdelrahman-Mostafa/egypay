package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Action;
import io.github.engabdelrahmanmostafa.egypay.gateway.Capabilities;
import io.github.engabdelrahmanmostafa.egypay.gateway.CardToken;
import io.github.engabdelrahmanmostafa.egypay.gateway.Checkout;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Inquiry;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Operation;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationResult;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationStatus;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.routing.Context.RoutingContext;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.Decision;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.MergedRules;
import io.github.engabdelrahmanmostafa.egypay.routing.Route;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RuleEntry;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RuleSet;
import io.github.engabdelrahmanmostafa.egypay.routing.Validate.Report;
import io.github.engabdelrahmanmostafa.egypay.store.NewTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.OutboxEntry;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentIntent;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentRefund;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Source;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.store.TransactionEvent;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * The payment service: checkouts, inquiries, refunds, voids, captures, cancellations, manual marks
 * and reconciliation, kept in step with the providers. It works on one scope's records (the current
 * owner by default).
 */
public final class Payments {
  private final Egypay e;
  private final Scope scope;

  public Payments(Egypay e) {
    this(e, Scope.CURRENT);
  }

  public Payments(Egypay e, Scope scope) {
    this.e = e;
    this.scope = scope;
  }

  /** A payment reconciliation could not inquire. */
  public record ReconcileFailure(String reference, String error) {}

  /** What a reconciliation did. */
  public record ReconcileReport(long checked, long changed, List<ReconcileFailure> failed) {}

  /** The outcome of applying an update. */
  public record Applied(PaymentTransaction payment, boolean changed, boolean mismatch) {}

  /** What a rules-routed attempt records. */
  public record RoutedColumns(Money baseAmount, Long fxQuoteId, String routingRule) {}

  /** The manager. */
  public Egypay egypay() {
    return e;
  }

  /** The service on another scope's records. */
  public Payments scope(Scope s) {
    return new Payments(e, s);
  }

  /** The service's scope. */
  public Scope currentScope() {
    return scope;
  }

  /** The owner the service's scope stands for in ctx. */
  public String owner(Ctx ctx) {
    return Tenancy.ownerOf(ctx, scope);
  }

  /** ctx bound to the database owner's records live in, running as owner. */
  public Ctx in(Ctx ctx, String owner) {
    return Tenancy.withTenant(e.storage(ctx, owner), owner);
  }

  private String url(String kind, String provider, String owner) {
    Config config = e.config();
    String url =
        Config.trimTrailingSlashes(config.appUrl)
            + "/"
            + config.prefix
            + "/"
            + kind
            + "/"
            + provider;
    if (!owner.equals(Tenancy.CENTRAL_OWNER)) {
      url += "/" + owner;
    }
    return url;
  }

  /** The webhook URL of a gateway for the service's owner. */
  public String webhookUrl(String provider, Ctx ctx) {
    return url("webhooks", provider, owner(ctx));
  }

  /** The return URL of a gateway for the service's owner. */
  public String returnUrl(String provider, Ctx ctx) {
    return url("return", provider, owner(ctx));
  }

  /** The payout service for this scope. */
  public Payouts payouts() {
    return new Payouts(this);
  }

  /** The active cards saved for customer in this scope, newest first. */
  public List<SavedCard> savedCards(String customer, Ctx ctx) {
    return Cards.savedCards(this, customer, ctx);
  }

  /** Forget a saved card (the token is erased). */
  public void deleteSavedCard(long id, Ctx ctx) {
    Cards.deleteSavedCard(this, id, ctx);
  }

  /**
   * Charge saved card cardId; the request's customer id must be the card's customer. It runs on the
   * gateway that saved the card and is stored like any checkout.
   */
  public StartedPayment chargeSavedCard(long cardId, CheckoutRequest request, Ctx ctx) {
    return Cards.chargeSavedCard(this, cardId, request, ctx);
  }

  /** A gateway with owner's credentials (and owner's egypay settings). */
  public Driver driverFor(String owner, String name, Ctx ctx) {
    return e.withOwnerSettings(ctx, owner, e.driverFor(owner, name, ctx));
  }

  /**
   * Start a payment on provider ("" for the default gateway): reserve the row, call the provider
   * outside any transaction and store the outcome.
   */
  public StartedPayment checkout(String provider, CheckoutRequest request, Ctx ctx) {
    String owner = owner(ctx);
    if (provider == null || provider.isEmpty()) {
      provider = e.defaultDriverName(Tenancy.withTenant(ctx, owner));
    }
    return start(ctx, owner, provider, request, null);
  }

  /** checkout in the background ctx. */
  public StartedPayment checkout(String provider, CheckoutRequest request) {
    return checkout(provider, request, Ctx.BACKGROUND);
  }

  StartedPayment start(
      Ctx ctx, String owner, String provider, CheckoutRequest request, CardToken savedCard) {
    return startAttempt(ctx, owner, provider, request, null, savedCard, null);
  }

  void requireTenant(Ctx ctx, String owner, String onBehalfOf) {
    if (!owner.equals(Tenancy.CENTRAL_OWNER) || onBehalfOf.isEmpty()) {
      throw EgypayException.invalidRequest(
          "only the central application collects on behalf of a tenant");
    }
    TenantResolver tenants = e.tenancy();
    if (tenants != null) {
      Json.Obj found;
      try {
        found = tenants.tenant(ctx, onBehalfOf);
      } catch (EgypayException err) {
        throw err;
      } catch (RuntimeException err) {
        throw EgypayException.framework(String.valueOf(err.getMessage()), err);
      }
      if (found == null) {
        throw EgypayException.notFound("tenant `" + onBehalfOf + "`");
      }
    }
  }

  /**
   * start for an attempt of intent (null: a plain checkout); routed carries what a rules-routed
   * attempt records.
   */
  StartedPayment startAttempt(
      Ctx ctx,
      String owner,
      String provider,
      CheckoutRequest request,
      PaymentIntent intent,
      CardToken savedCard,
      RoutedColumns routed) {
    request.validate();
    String beneficiary = "";
    if (request.onBehalfOf() != null) {
      requireTenant(ctx, owner, request.onBehalfOf());
      beneficiary = request.onBehalfOf();
    }
    Driver driver = driverFor(owner, provider, ctx);
    List<String> kinds = new ArrayList<>();
    for (Method m : request.methods()) {
      kinds.add(m.type());
    }
    // A rules-routed attempt was checked against per-currency limits by the decision.
    Driver.availability(driver, request.amount(), kinds, routed == null);
    if (!driver.circuitClosed(ctx)) {
      throw EgypayException.circuitOpen(provider);
    }
    String tenant = owner;
    String print = fingerprint(provider, request);
    Ctx sctx = in(ctx, owner);

    if (intent == null && request.idempotencyKey() != null) {
      String key = request.idempotencyKey();
      PaymentTransaction existing = Store.findByIdempotencyKey(sctx, tenant, key);
      if (existing != null) {
        StartedPayment started = replay(existing, print, key);
        if (started != null) {
          return started;
        }
        Store.removeByIdempotencyKey(sctx, tenant, key);
      }
    }

    if (request.webhookUrl() == null) {
      request.webhookUrl(url("webhooks", provider, owner));
    }
    if (request.returnUrl() == null) {
      request.returnUrl(url("return", provider, owner));
    }
    // A provider that keeps customers (Stripe) reuses the one it made for this customer.
    Cards.withProviderCustomer(sctx, tenant, provider, request);
    Json.Obj metadata = request.metadata() == null ? Json.obj() : request.metadata().copy();
    Json save = request.options() == null ? null : request.options().get("save_card");
    if ((save instanceof Json.Bool b && b.value())
        || (save instanceof Json.Str s && s.value().equals("true"))) {
      metadata.put("egypay_save_card", true);
    }
    NewTransaction n =
        new NewTransaction(
                provider, driver.config().driver(), request.reference(), request.amount())
            .tenantId(tenant)
            .idempotencyKey(request.idempotencyKey())
            .fingerprint(print)
            .method(request.primaryMethod())
            .description(request.description())
            .customer(request.customer() == null ? Json.NULL : Json.of(request.customer()))
            .metadata(metadata)
            .beneficiaryId(beneficiary);
    if (intent != null) {
      n.intentId(intent.id());
    }
    if (routed != null) {
      n.baseAmount(routed.baseAmount());
      n.fxQuoteId(routed.fxQuoteId());
      n.routingRule(routed.routingRule());
    }
    Long inserted = Store.insertTransaction(sctx, n);
    if (inserted == null) {
      // Lost a race on the idempotency key, or the reference is taken.
      if (request.idempotencyKey() != null) {
        PaymentTransaction existing =
            Store.findByIdempotencyKey(sctx, tenant, request.idempotencyKey());
        if (existing != null) {
          StartedPayment started = replay(existing, print, request.idempotencyKey());
          if (started != null) {
            return started;
          }
        }
      }
      throw EgypayException.invalidRequest(
          "payment reference `" + request.reference() + "` is already used");
    }
    long id = inserted;

    Checkout checkout;
    try {
      checkout =
          savedCard != null
              ? driver.chargeSaved(request, savedCard, ctx)
              : driver.checkout(request, ctx);
    } catch (RuntimeException error) {
      try {
        recordFailedStart(sctx, id, error);
      } catch (RuntimeException recordError) {
        e.log()
            .error(
                "egypay could not record a failed checkout",
                Map.of(
                    "reference", request.reference(),
                    "error", String.valueOf(recordError.getMessage())));
      }
      throw error;
    }

    boolean settled = checkout.status() == Status.PAID || checkout.status() == Status.AUTHORIZED;
    Status created = checkout.status();
    Outbox.Rows out =
        Store.transaction(
            sctx,
            () -> {
              Outbox.Rows rows = new Outbox.Rows();
              Store.update(
                  sctx,
                  id,
                  Store.values(
                      "provider_reference", checkout.providerReference(),
                      "action", Store.jsonText(checkout.action()),
                      "raw_request", Store.jsonText(checkout.rawRequest()),
                      "raw_response", Store.jsonText(checkout.rawResponse())));
              // A webhook may already have moved the payment on: only a payment still pending
              // takes the creation status.
              if (created == Status.REQUIRES_ACTION) {
                Store.updateIfStatus(sctx, id, Status.PENDING, Store.values("status", created));
              }
              Status to = settled ? Status.PENDING : created;
              long history =
                  Store.recordEvent(sctx, id, null, to, Source.CHECKOUT, null, null, null);
              PaymentTransaction payment = Store.findId(sctx, id);
              if (payment != null) {
                rows.mirror(sctx, payment, history);
              }
              return rows;
            });
    Outbox.deliver(this, ctx, owner, out);
    PaymentTransaction payment;
    if (settled) {
      // A charge that settled on creation (a saved card): the same checks and events as a webhook.
      Update u = new Update(created, Source.CHECKOUT);
      u.policy = driver.config().amountPolicy();
      u.amount = checkout.amount();
      u.providerReference = checkout.providerReference();
      payment = apply(ctx, owner, id, u).payment();
    } else {
      payment = Store.findId(sctx, id);
    }
    if (payment == null) {
      throw EgypayException.notFound("payment `" + request.reference() + "`");
    }
    e.log()
        .info(
            "egypay checkout stored",
            Map.of(
                "provider", provider,
                "reference", payment.reference(),
                "status", payment.status().wire()));
    return new StartedPayment(payment, checkout);
  }

  void recordFailedStart(Ctx sctx, long id, RuntimeException cause) {
    String message = String.valueOf(cause.getMessage());
    boolean unknown = ambiguous(cause);
    Store.run(
        sctx,
        () -> {
          if (unknown) {
            Store.update(sctx, id, Store.values("last_error", message));
            Store.recordEvent(
                sctx,
                id,
                Status.PENDING,
                Status.PENDING,
                Source.CHECKOUT,
                null,
                "outcome unknown, left for reconciliation: " + message,
                null);
            return;
          }
          Store.update(
              sctx,
              id,
              Store.values(
                  "status", "failed", "failed_at", Store.now(sctx), "last_error", message));
          Store.recordEvent(
              sctx, id, Status.PENDING, Status.FAILED, Source.CHECKOUT, null, message, null);
        });
  }

  /** The payment with reference (null when there is none). */
  public PaymentTransaction find(String reference, Ctx ctx) {
    String owner = owner(ctx);
    return Store.find(in(ctx, owner), owner, reference);
  }

  /** find in the background ctx. */
  public PaymentTransaction find(String reference) {
    return find(reference, Ctx.BACKGROUND);
  }

  /** The payment with reference (not_found when there is none). */
  public PaymentTransaction findOrFail(String reference, Ctx ctx) {
    PaymentTransaction payment = find(reference, ctx);
    if (payment == null) {
      throw EgypayException.notFound("payment `" + reference + "`");
    }
    return payment;
  }

  /** A payment's status history, oldest first. */
  public List<TransactionEvent> history(String reference, Ctx ctx) {
    PaymentTransaction payment = findOrFail(reference, ctx);
    return Store.history(in(ctx, payment.tenantId()), payment.id());
  }

  /** A payment's refunds, oldest first. */
  public List<PaymentRefund> refunds(String reference, Ctx ctx) {
    PaymentTransaction payment = findOrFail(reference, ctx);
    return Store.refundsOf(in(ctx, payment.tenantId()), payment.id());
  }

  /** A payment's outbox entries, oldest first. */
  public List<OutboxEntry> outbox(String reference, Ctx ctx) {
    PaymentTransaction payment = findOrFail(reference, ctx);
    return Store.outboxFor(in(ctx, payment.tenantId()), payment.id());
  }

  /** Inquire the provider and apply what it reports. */
  public PaymentTransaction sync(String reference, Ctx ctx) {
    return syncPayment(ctx, findOrFail(reference, ctx)).payment();
  }

  /** Store the provider's ids a verified webhook named, when the payment lacks them. */
  PaymentTransaction rememberIds(
      Ctx ctx, PaymentTransaction payment, String providerReference, String transactionId) {
    Map<String, Object> values = new HashMap<>();
    if (payment.providerReference() == null
        && providerReference != null
        && !providerReference.isEmpty()) {
      values.put("provider_reference", providerReference);
    }
    if (payment.transactionId() == null && transactionId != null && !transactionId.isEmpty()) {
      values.put("transaction_id", transactionId);
    }
    if (values.isEmpty()) {
      return payment;
    }
    Ctx sctx = in(ctx, payment.tenantId());
    Store.update(sctx, payment.id(), values);
    PaymentTransaction found = Store.findId(sctx, payment.id());
    if (found == null) {
      throw EgypayException.notFound("payment #" + payment.id());
    }
    return found;
  }

  Applied syncPayment(Ctx ctx, PaymentTransaction payment) {
    if (payment.isMirror()) {
      throw EgypayException.invalidState(
          payment.reference(), "a mirror", "inquired (it follows the collecting payment)");
    }
    String owner = payment.tenantId();
    Driver driver = driverFor(owner, payment.provider(), ctx);
    Inquiry inquiry = driver.inquire(payment.paymentRef(), ctx);
    if (inquiry.completion() != null
        && (inquiry.status() == Status.PENDING || inquiry.status() == Status.REQUIRES_ACTION)) {
      Inquiry completed = completeOnce(ctx, owner, payment, driver);
      if (completed != null) {
        inquiry = completed;
      }
    }
    Update u = Update.fromInquiry(inquiry);
    u.policy = driver.config().amountPolicy();
    return apply(ctx, owner, payment.id(), u);
  }

  /**
   * Ask the provider to complete a payment that needs it, once (claimed under the row, so parallel
   * inquiries don't complete twice).
   */
  Inquiry completeOnce(Ctx ctx, String owner, PaymentTransaction payment, Driver driver) {
    long staleSeconds = 120;
    Ctx sctx = in(ctx, owner);
    boolean claimed =
        Store.transaction(
            sctx,
            () -> {
              if (!Intents.intentAllowsCompletion(sctx, payment)) {
                return false;
              }
              return Store.claimCompletion(sctx, payment.id(), staleSeconds);
            });
    if (!claimed) {
      return null;
    }
    try {
      return driver.complete(payment.paymentRef(), ctx);
    } catch (RuntimeException error) {
      if (!ambiguous(error)) {
        // The provider certainly did nothing: the next sync may try again.
        Map<String, Object> v = new HashMap<>();
        v.put("completion_requested_at", null);
        Store.update(sctx, payment.id(), v);
      }
      throw error;
    }
  }

  /** Apply an update under the payment's row lock and deliver the events it produced. */
  Applied apply(Ctx ctx, String owner, long id, Update u) {
    Ctx sctx = in(ctx, owner);
    Object[] done =
        Store.transaction(
            sctx,
            () -> {
              Outbox.Rows rows = new Outbox.Rows();
              Applied result = applyLocked(sctx, id, u, rows);
              Cards.keepCard(this, sctx, u, result);
              return new Object[] {result, rows};
            });
    Outbox.deliver(this, ctx, owner, (Outbox.Rows) done[1]);
    return (Applied) done[0];
  }

  /**
   * Refund (part of) a payment. The amount is reserved under the payment's row before the provider
   * is called, so parallel refunds never exceed it; a refund reference already used returns that
   * refund.
   */
  public PaymentRefund refund(String reference, RefundRequest request, Ctx ctx) {
    PaymentTransaction payment = findOrFail(reference, ctx);
    String owner = payment.tenantId();
    if (payment.isMirror()) {
      throw EgypayException.invalidState(
          payment.reference(), "a mirror", "refunded here (refund the collecting payment)");
    }
    if (request.amount().minor() <= 0) {
      throw EgypayException.invalidRequest("a refund amount must be positive");
    }
    if (!request.amount().currency().equals(payment.amount().currency())) {
      throw EgypayException.invalidRequest(
          "a "
              + payment.amount().currency()
              + " payment cannot be refunded in "
              + request.amount().currency());
    }
    if (request.refundReference() == null || request.refundReference().isEmpty()) {
      request =
          new RefundRequest(
              request.amount(), request.reason(), "ref_" + CheckoutRequest.randomToken(24));
    }
    RefundRequest req = request;
    Ctx sctx = in(ctx, owner);
    PaymentRefund existing = Store.findRefund(sctx, payment.tenantId(), req.refundReference());
    if (existing != null) {
      if (existing.paymentTransactionId() != payment.id()
          || existing.amountMinor() != req.amount().minor()) {
        throw EgypayException.idempotencyConflict(req.refundReference());
      }
      return existing;
    }
    Driver driver = driverFor(owner, payment.provider(), ctx);
    Capabilities caps = driver.capabilities();
    if (!caps.supports(Operation.REFUND)) {
      throw EgypayException.unsupported(driver.config().driver(), Operation.REFUND);
    }
    String refundReference = req.refundReference();
    PaymentRefund held =
        Store.transaction(
            sctx,
            () -> {
              PaymentTransaction current = Store.lock(sctx, payment.id());
              if (current.status() != Status.PAID
                  && current.status() != Status.PARTIALLY_REFUNDED) {
                throw EgypayException.invalidState(
                    current.reference(), current.status().wire(), "refunded");
              }
              long inFlight = 0;
              for (PaymentRefund r : Store.refundsOf(sctx, current.id())) {
                if (r.status().equals("pending")) {
                  inFlight += r.amountMinor();
                }
              }
              long refundable = current.amount().minor() - current.refunded().minor() - inFlight;
              if (req.amount().minor() > refundable) {
                throw EgypayException.refundExceedsPaid(
                    req.amount().decimal(),
                    new Money(Math.max(refundable, 0), current.amount().currency()).decimal());
              }
              if (!caps.partialRefunds() && req.amount().minor() != refundable) {
                throw EgypayException.invalidRequest(
                    "`" + current.provider() + "` only refunds the full remaining amount");
              }
              PaymentRefund reserved =
                  Store.insertRefund(
                      sctx, current, refundReference, refundReference, req.amount(), req.reason());
              if (reserved == null) {
                throw EgypayException.idempotencyConflict(refundReference);
              }
              return reserved;
            });
    OperationResult result;
    try {
      result = driver.refund(payment.paymentRef(), req, ctx);
    } catch (RuntimeException error) {
      // A timeout or an unreadable answer may hide a refund the provider made: the reservation
      // stays pending until completeRefund settles it, so a retry can't refund twice. A clear
      // refusal releases it.
      Store.updateRefund(
          sctx,
          held.id(),
          Store.values(
              "status",
              ambiguous(error) ? "pending" : "failed",
              "last_error",
              String.valueOf(error.getMessage())));
      throw error;
    }
    return finishRefund(ctx, owner, held, result.status(), result.providerId(), result.raw());
  }

  /** Settle a refund whose outcome was unknown (the provider confirmed it later). */
  public PaymentRefund completeRefund(
      String refundReference, OperationStatus status, String providerId, Ctx ctx) {
    String owner = owner(ctx);
    PaymentRefund refund = Store.findRefund(in(ctx, owner), owner, refundReference);
    if (refund == null) {
      throw EgypayException.notFound("refund `" + refundReference + "`");
    }
    return finishRefund(ctx, owner, refund, status, providerId, null);
  }

  PaymentRefund finishRefund(
      Ctx ctx,
      String owner,
      PaymentRefund refund,
      OperationStatus status,
      String providerId,
      Json raw) {
    Ctx sctx = in(ctx, owner);
    Object[] done =
        Store.transaction(
            sctx,
            () -> {
              Outbox.Rows rows = new Outbox.Rows();
              PaymentTransaction current = Store.lock(sctx, refund.paymentTransactionId());
              PaymentRefund stored =
                  Store.findRefund(sctx, refund.tenantId(), refund.refundReference());
              if (stored == null) {
                throw EgypayException.notFound("refund `" + refund.refundReference() + "`");
              }
              if (!stored.status().equals("pending")) {
                return new Object[] {stored, rows};
              }
              Map<String, Object> values = new HashMap<>();
              if (providerId != null) {
                values.put("provider_id", providerId);
              }
              if (raw != null && raw != Json.NULL) {
                values.put("raw", Store.jsonText(raw));
              }
              switch (status) {
                case PENDING -> Store.updateRefund(sctx, stored.id(), values);
                case FAILED -> {
                  values.put("status", "failed");
                  Store.updateRefund(sctx, stored.id(), values);
                }
                case SUCCEEDED -> {
                  values.put("status", "succeeded");
                  Store.updateRefund(sctx, stored.id(), values);
                  // The refunded total is the larger of what the provider last reported and the
                  // refunds egypay recorded as succeeded; never their sum.
                  long recorded = 0;
                  for (PaymentRefund r : Store.refundsOf(sctx, current.id())) {
                    if (r.status().equals("succeeded")) {
                      recorded += r.amountMinor();
                    }
                  }
                  long refunded =
                      Math.min(
                          Math.max(current.refunded().minor(), recorded), current.amount().minor());
                  Status next = refundStatus(refunded, current.amount().minor());
                  boolean moves = current.status().canTransitionTo(next);
                  Map<String, Object> change = new HashMap<>();
                  change.put("refunded_minor", refunded);
                  change.put("refunded_at", Store.now(sctx));
                  if (moves) {
                    change.put("status", next);
                  }
                  Store.update(sctx, current.id(), change);
                  Status to = moves ? next : current.status();
                  Money amount = stored.amount();
                  String note = "refund " + stored.refundReference() + " of " + amount.decimal();
                  long history =
                      Store.recordEvent(
                          sctx, current.id(), current.status(), to, Source.REFUND, null, note, raw);
                  PaymentTransaction payment = Store.findId(sctx, current.id());
                  if (payment == null) {
                    throw EgypayException.notFound("payment #" + current.id());
                  }
                  rows.statusChanged(
                      sctx,
                      payment,
                      current.status(),
                      Source.REFUND,
                      amount,
                      stored.refundReference(),
                      history);
                }
              }
              stored = Store.findRefund(sctx, refund.tenantId(), refund.refundReference());
              if (stored == null) {
                throw EgypayException.notFound("refund `" + refund.refundReference() + "`");
              }
              return new Object[] {stored, rows};
            });
    Outbox.deliver(this, ctx, owner, (Outbox.Rows) done[1]);
    PaymentRefund finished = (PaymentRefund) done[0];
    if (finished.status().equals("failed")) {
      String provider = "";
      try {
        PaymentTransaction p = Store.findId(sctx, finished.paymentTransactionId());
        provider = p == null ? "" : p.provider();
      } catch (RuntimeException err) {
        // the error names no provider
      }
      throw EgypayException.provider(
          provider, 0, "", "refund `" + finished.refundReference() + "` failed");
    }
    return finished;
  }

  private PaymentTransaction operate(
      Ctx ctx,
      String reference,
      String operation,
      List<Status> allowed,
      Status target,
      Source source,
      BiFunction<Driver, PaymentTransaction, OperationResult> call) {
    PaymentTransaction payment = findOrFail(reference, ctx);
    String verb =
        operation.equals("void")
            ? "voided"
            : operation.equals("capture") ? "captured" : "cancelled";
    if (!allowed.contains(payment.status()) || payment.isMirror()) {
      throw EgypayException.invalidState(
          payment.reference(), payment.isMirror() ? "a mirror" : payment.status().wire(), verb);
    }
    String owner = payment.tenantId();
    Driver driver = driverFor(owner, payment.provider(), ctx);
    OperationResult result = call.apply(driver, payment);
    switch (result.status()) {
      case SUCCEEDED -> {
        Update u = new Update(target, source);
        u.payload = result.raw();
        Applied applied = apply(ctx, owner, payment.id(), u);
        if (applied.payment() == null) {
          throw EgypayException.notFound("payment `" + reference + "`");
        }
        return applied.payment();
      }
      case PENDING -> {
        return payment;
      }
      default -> {}
    }
    throw EgypayException.provider(
        driver.config().driver(),
        0,
        "",
        "the provider did not accept the " + operation + " request");
  }

  /** Void an authorized or paid payment. */
  public PaymentTransaction voidPayment(String reference, Ctx ctx) {
    return operate(
        ctx,
        reference,
        "void",
        List.of(Status.AUTHORIZED, Status.PAID),
        Status.VOIDED,
        Source.VOID,
        (d, payment) -> d.voidPayment(payment.paymentRef(), ctx));
  }

  /** Capture an authorized payment (amount null: all of it). */
  public PaymentTransaction capture(String reference, Money amount, Ctx ctx) {
    return operate(
        ctx,
        reference,
        "capture",
        List.of(Status.AUTHORIZED),
        Status.PAID,
        Source.CAPTURE,
        (d, payment) ->
            d.capture(payment.paymentRef(), amount == null ? payment.amount() : amount, ctx));
  }

  /** Cancel an open payment. */
  public PaymentTransaction cancel(String reference, Ctx ctx) {
    return operate(
        ctx,
        reference,
        "cancel",
        List.of(Status.PENDING, Status.REQUIRES_ACTION),
        Status.CANCELLED,
        Source.CANCEL,
        (d, payment) -> d.cancel(payment.paymentRef(), ctx));
  }

  /**
   * Move a payment to status by hand (a payment taken at a branch…), with a note in its history.
   * Only forward moves are allowed.
   */
  public PaymentTransaction mark(String reference, Status status, String note, Ctx ctx) {
    PaymentTransaction payment = findOrFail(reference, ctx);
    if (payment.isMirror()) {
      throw EgypayException.invalidState(
          payment.reference(), "a mirror", "marked here (mark the collecting payment)");
    }
    if (!payment.status().canTransitionTo(status)) {
      throw EgypayException.invalidState(
          payment.reference(), payment.status().wire(), "marked " + status.wire());
    }
    Update u = new Update(status, Source.MANUAL);
    u.note = note;
    Applied result = apply(ctx, payment.tenantId(), payment.id(), u);
    if (result.payment() == null) {
      throw EgypayException.notFound("payment `" + reference + "`");
    }
    return result.payment();
  }

  /**
   * Inquire open payments untouched for olderThanMs (at most limit, oldest first, no older than the
   * configured maximum age), then deliver events whose delivery failed earlier.
   */
  public ReconcileReport reconcile(long olderThanMs, int limit, Ctx ctx) {
    String owner = owner(ctx);
    Ctx sctx = in(ctx, owner);
    Instant at = Store.now(sctx);
    Instant before = at.minusMillis(olderThanMs);
    long maxAge = Math.min(e.config().reconcileMaxAgeDays, 36_500);
    Instant notBefore = at.minusSeconds(maxAge * 24 * 3600);
    List<PaymentTransaction> open = Store.staleOpen(sctx, before, notBefore, limit, owner);
    long checked = 0;
    long changed = 0;
    List<ReconcileFailure> failed = new ArrayList<>();
    for (PaymentTransaction payment : open) {
      checked++;
      Applied result;
      try {
        result = syncPayment(ctx, payment);
      } catch (RuntimeException error) {
        Store.touch(sctx, payment.id());
        failed.add(new ReconcileFailure(payment.reference(), String.valueOf(error.getMessage())));
        continue;
      }
      if (result.changed()) {
        changed++;
      } else {
        Store.touch(sctx, payment.id());
      }
    }
    // Events whose delivery failed earlier.
    deliverOutbox(60_000, limit, ctx);
    return new ReconcileReport(checked, changed, failed);
  }

  // Webhooks.

  /**
   * Verify a webhook for provider, store it once and apply it. The signature is checked before
   * anything is looked up or stored.
   */
  public Webhooks.Response handleWebhook(String provider, IncomingRequest request, Ctx ctx) {
    return Webhooks.handleWebhook(this, ctx, provider, request);
  }

  /**
   * Accept a webhook on the shared callback URL: the one gateway whose signature verifies it (of
   * EGYPAY_CALLBACK_GATEWAYS, or every configured gateway) takes it.
   */
  public Webhooks.Response handleAnyWebhook(IncomingRequest request, Ctx ctx) {
    return Webhooks.handleAnyWebhook(this, ctx, request);
  }

  /** Process a stored webhook receipt (the queued job's work). */
  public Webhooks.Outcome processReceipt(long id, Ctx ctx) {
    return Webhooks.processReceipt(this, ctx, id);
  }

  /**
   * Process again the owner's receipts whose processing failed (last tried more than olderThanMs
   * ago, at most limit, fewer than maxAttempts tries).
   */
  public Webhooks.Retry retryWebhooks(long olderThanMs, int limit, long maxAttempts, Ctx ctx) {
    return Webhooks.retryWebhooks(this, ctx, olderThanMs, limit, maxAttempts);
  }

  // Outbox.

  /**
   * Deliver the service owner's events whose delivery failed (rows last touched more than
   * olderThanMs ago, at most limit). Call it from a scheduler.
   */
  public Outbox.Delivery deliverOutbox(long olderThanMs, int limit, Ctx ctx) {
    return Outbox.deliverOutbox(this, ctx, olderThanMs, limit);
  }

  // Intents and the rules-routed checkout.

  /** Create an intent for request (an idempotency key returns the same intent). */
  public PaymentIntent createIntent(CheckoutRequest request, Ctx ctx) {
    return Intents.createIntent(this, request, ctx);
  }

  /** An intent of this scope by reference (null when there is none). */
  public PaymentIntent intent(String reference, Ctx ctx) {
    return Intents.findScopeIntent(this, reference, ctx);
  }

  /** The attempts of an intent, oldest first. */
  public List<PaymentTransaction> attempts(String intentReference, Ctx ctx) {
    return Intents.attempts(this, intentReference, ctx);
  }

  /** Cancel an open intent. */
  public PaymentIntent cancelIntent(String intentReference, Ctx ctx) {
    return Intents.cancelIntent(this, intentReference, ctx);
  }

  /**
   * Collect request through route's gateways (null: the configured route, or the routing rules).
   */
  public StartedPayment checkoutRouted(CheckoutRequest request, Route route, Ctx ctx) {
    return Intents.checkoutRouted(this, request, route, ctx);
  }

  /** Collect request with the routing rules and an explicit routing context. */
  public StartedPayment checkoutRoutedWith(
      CheckoutRequest request, RoutingContext context, Ctx ctx) {
    return Intents.checkoutRoutedWith(this, request, context, ctx);
  }

  /** Every gateway × method that could take an intent now, for a picker. */
  public List<Intents.GatewayOption> options(String intentReference, Ctx ctx) {
    return Intents.options(this, intentReference, ctx);
  }

  /** Run the customer's choice for an intent. */
  public StartedPayment execute(String intentReference, Intents.Selection selection, Ctx ctx) {
    return Intents.execute(this, intentReference, selection, ctx);
  }

  /** Refund an amount in the intent's (base) currency. */
  public PaymentRefund refundInBase(
      String reference, Money baseAmount, RefundRequest request, Ctx ctx) {
    return Intents.refundInBase(this, reference, baseAmount, request, ctx);
  }

  /** The merged routing rules of this scope. */
  public MergedRules routingRules(Ctx ctx) {
    return Routed.routingRules(this, ctx);
  }

  /** The routing decision of an intent with today's facts (null when the scope has no rules). */
  public Decision decision(String intentReference, Ctx ctx) {
    return Routed.decision(this, intentReference, ctx);
  }

  /** Take an intent's routing decision again with the current rules. */
  public Decision refreshDecision(String intentReference, RoutingContext context, Ctx ctx) {
    return Routed.refreshDecision(this, intentReference, context, ctx);
  }

  /** Evaluate the scope's rules for a routing context without storing anything. */
  public Decision simulate(RoutingContext context, Ctx ctx) {
    return Routed.simulate(this, context, ctx);
  }

  /** Validate the scope's merged routing rules against its live gateways. */
  public Report validateRoutingRules(Ctx ctx) {
    return RoutingAdmin.validateRoutingRules(this, ctx);
  }

  /** Validate a rule set document against the scope's live gateways. */
  public Report validateRuleSet(Json document, Ctx ctx) {
    return RoutingAdmin.validateRuleSet(this, document, ctx);
  }

  /**
   * Validate a rule and, when it has no errors, store it in the payment_routing_rules table for
   * this scope (at position, null: its place or last), recording who changed it.
   */
  public Report putRoutingRule(RuleEntry entry, Long position, String updatedBy, Ctx ctx) {
    return RoutingAdmin.putRoutingRule(this, entry, position, updatedBy, ctx);
  }

  /** Remove a stored rule of this scope; false when there was none. */
  public boolean deleteRoutingRule(String id, Ctx ctx) {
    return RoutingAdmin.deleteRoutingRule(this, id, ctx);
  }

  /** The rule set that routes exactly as the current (0.2) route does. */
  public RuleSet exportRoutingRules(Ctx ctx) {
    return RoutingAdmin.exportRoutingRules(this, ctx);
  }

  // Helpers.

  static boolean ambiguous(Throwable error) {
    return error instanceof EgypayException e && e.isAmbiguous();
  }

  /**
   * What a checkout asked for, so an idempotency key reused for a different payment is refused:
   * sha256 of "provider|amount minor|currency|method kinds".
   */
  public static String fingerprint(String provider, CheckoutRequest request) {
    List<String> kinds = new ArrayList<>();
    for (Method m : request.methods()) {
      kinds.add(m.type());
    }
    String text =
        provider
            + "|"
            + request.amount().minor()
            + "|"
            + request.amount().currency()
            + "|"
            + String.join(",", kinds);
    return sha256(text);
  }

  static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException err) {
      throw new IllegalStateException(err);
    }
  }

  private static String timestampColumn(Status status) {
    return switch (status) {
      case AUTHORIZED -> "authorized_at";
      case PAID -> "paid_at";
      case FAILED -> "failed_at";
      case REFUNDED, PARTIALLY_REFUNDED -> "refunded_at";
      case VOIDED -> "voided_at";
      case EXPIRED -> "expired_at";
      case CANCELLED -> "cancelled_at";
      default -> "";
    };
  }

  private static Status refundStatus(long refunded, long amount) {
    return refunded >= amount ? Status.REFUNDED : Status.PARTIALLY_REFUNDED;
  }

  /**
   * Answer a checkout whose idempotency key was used before: the earlier checkout (same request),
   * null to start again (the earlier one failed before reaching the provider), or an error.
   */
  private static StartedPayment replay(PaymentTransaction existing, String print, String key) {
    if (existing.fingerprint() == null || !existing.fingerprint().equals(print)) {
      throw EgypayException.idempotencyConflict(key);
    }
    if (existing.action() == null) {
      if (existing.status() == Status.FAILED) {
        return null;
      }
      String status =
          existing.lastError() != null ? "awaiting the provider's confirmation" : "being created";
      throw EgypayException.invalidState(existing.reference(), status, "checked out again");
    }
    return StartedPayment.from(existing, existing.action(), true);
  }

  static StartedPayment startedFrom(PaymentTransaction payment, Action action, boolean replayed) {
    return StartedPayment.from(payment, action, replayed);
  }

  private static String amountProblem(PaymentTransaction current, Update u, boolean settles) {
    if (!settles) {
      return "";
    }
    boolean checked =
        u.source == Source.WEBHOOK || u.source == Source.INQUIRY || u.source == Source.CHECKOUT;
    if (u.amount == null) {
      return checked
          ? "amount missing: the provider reported " + u.status.wire() + " without an amount"
          : "";
    }
    boolean atLeast =
        u.policy == io.github.engabdelrahmanmostafa.egypay.gateway.AmountPolicy.AT_LEAST;
    boolean ok = u.amount.currency().equals(current.amount().currency());
    if (ok) {
      ok =
          atLeast
              ? u.amount.minor() >= current.amount().minor()
              : u.amount.minor() == current.amount().minor();
    }
    if (ok) {
      return "";
    }
    return "amount mismatch: expected "
        + (atLeast ? "at least " : "")
        + current.amount().decimal()
        + " "
        + current.amount().currency()
        + ", provider reported "
        + u.amount.decimal()
        + " "
        + u.amount.currency()
        + " as "
        + u.status.wire();
  }

  /**
   * Apply an update to the payment under its row lock: the forward-only status machine, the amount
   * check, refund totals, timestamps, history and outbox rows.
   */
  static Applied applyLocked(Ctx ctx, long id, Update u, Outbox.Rows out) {
    PaymentTransaction current = Store.lock(ctx, id);
    Status from = current.status();

    // Settling needs the provider's amount and currency to match the stored ones.
    boolean settles =
        (u.status == Status.PAID || u.status == Status.AUTHORIZED)
            && current.status().canTransitionTo(u.status);
    String problem = amountProblem(current, u, settles);
    if (!problem.isEmpty()) {
      Store.update(ctx, id, Store.values("last_error", problem));
      long history =
          Store.recordEvent(
              ctx, id, from, current.status(), u.source, u.rawStatus, problem, u.payload);
      PaymentTransaction payment = reload(ctx, id);
      out.mismatch(ctx, payment, u, history);
      return new Applied(payment, false, true);
    }

    Map<String, Object> values = new HashMap<>();
    boolean touched = false;
    if (current.providerReference() == null
        && u.providerReference != null
        && !u.providerReference.isEmpty()) {
      values.put("provider_reference", u.providerReference);
      touched = true;
    }
    if (u.transactionId != null
        && !u.transactionId.isEmpty()
        && !u.transactionId.equals(current.transactionId())
        && (current.transactionId() == null
            || ((u.status == Status.PAID || u.status == Status.AUTHORIZED)
                && !current.status().isPaid()))) {
      values.put("transaction_id", u.transactionId);
      touched = true;
    }

    // Refund totals reported by the provider (refunds made outside egypay, or inquiries).
    Status target = u.status;
    long refunded = current.refunded().minor();
    if (u.refunded != null
        && u.refunded.currency().equals(current.amount().currency())
        && u.refunded.minor() > current.refunded().minor()) {
      refunded = Math.min(u.refunded.minor(), current.amount().minor());
    } else if (u.status == Status.REFUNDED) {
      if (current.refunded().minor() == 0) {
        // Refunded outside egypay with no total reported: the provider says all of it.
        refunded = current.amount().minor();
      } else {
        // Some providers flag any refund as "refunded": the stored total stands.
        target = refundStatus(current.refunded().minor(), current.amount().minor());
      }
    }
    long refundDelta = refunded - current.refunded().minor();
    boolean refundProgress = refundDelta > 0 && (current.status().isPaid() || u.status.isPaid());
    if (refundProgress) {
      target = refundStatus(refunded, current.amount().minor());
      values.put("refunded_minor", refunded);
      values.put("refunded_at", Store.now(ctx));
      touched = true;
    }

    boolean transition = current.status().canTransitionTo(target);
    String review = "";
    if (transition) {
      values.put("status", target);
      String column = timestampColumn(target);
      if (!column.isEmpty() && !column.equals("refunded_at")) {
        values.put(column, Store.now(ctx));
      }
      if (u.method != null) {
        values.put("method", Store.jsonText(u.method));
      }
      if (settles && u.amount != null) {
        values.put("paid_minor", u.amount.minor());
      }
      if (target == Status.PAID
          && (current.status() == Status.FAILED
              || current.status() == Status.EXPIRED
              || current.status() == Status.CANCELLED)) {
        review =
            "paid after it was " + current.status().wire() + ": the customer may have paid twice";
      }
      touched = true;
    }
    if ((transition || touched) && u.rawStatus != null) {
      values.put("raw_status", u.rawStatus);
    }
    if (touched) {
      boolean ok = Store.updateIfStatus(ctx, id, current.status(), values);
      if (!ok) {
        // Another writer changed the status between the read and this write: its change stands.
        return new Applied(reload(ctx, id), false, false);
      }
    }

    // What the provider reports about the payer and the settlement, kept once.
    Map<String, Object> extra = new HashMap<>();
    if (current.payerCountry() == null && u.payerCountry != null) {
      String country = normalizeCountry(u.payerCountry);
      if (!country.isEmpty()) {
        extra.put("payer_country", country);
      }
    }
    if (current.settled() == null && u.settled != null) {
      extra.put("settled_minor", u.settled.minor());
      extra.put("settled_currency", u.settled.currency());
    }
    if (current.customerPaid() == null && u.customerPaid != null) {
      extra.put("customer_paid_minor", u.customerPaid.minor());
      extra.put("customer_paid_currency", u.customerPaid.currency());
    }
    if (!extra.isEmpty()) {
      Store.update(ctx, id, extra);
    }
    review = Intents.intentReview(ctx, current, u, transition, target, review);
    if (!review.isEmpty()) {
      Store.flagReview(ctx, id, review);
    }

    long history = 0;
    boolean recorded = false;
    if (transition || refundProgress) {
      Status to = transition ? target : current.status();
      String note = null;
      if (u.note != null && !review.isEmpty()) {
        note = u.note + "; " + review;
      } else if (u.note != null) {
        note = u.note;
      } else if (!review.isEmpty()) {
        note = review;
      }
      history = Store.recordEvent(ctx, id, from, to, u.source, u.rawStatus, note, u.payload);
      recorded = true;
    }
    PaymentTransaction payment = reload(ctx, id);
    if (recorded) {
      Money amount = refundDelta > 0 ? new Money(refundDelta, current.amount().currency()) : null;
      out.statusChanged(ctx, payment, current.status(), u.source, amount, null, history);
      if (!review.isEmpty()) {
        out.review(ctx, payment, review, history);
      }
    } else if (!review.isEmpty()) {
      // Flagged without a status change: the history records why, and the review is announced.
      history =
          Store.recordEvent(
              ctx, id, from, current.status(), u.source, u.rawStatus, review, u.payload);
      out.review(ctx, payment, review, history);
    }
    return new Applied(payment, transition, false);
  }

  private static PaymentTransaction reload(Ctx ctx, long id) {
    PaymentTransaction payment = Store.findId(ctx, id);
    if (payment == null) {
      throw EgypayException.notFound("payment #" + id);
    }
    return payment;
  }

  private static final Pattern COUNTRY = Pattern.compile("^[A-Z]{2}$");

  /** An ISO 3166-1 alpha-2 code upper-cased ("" when it isn't one). */
  public static String normalizeCountry(String value) {
    String code = value.trim().toUpperCase(java.util.Locale.ROOT);
    return COUNTRY.matcher(code).matches() ? code : "";
  }
}
