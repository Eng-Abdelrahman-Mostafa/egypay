package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.settings.Crypt;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Stored, idempotent payouts for one scope. Every payout is stored (payment_payouts) under an
 * idempotency key before the provider is called, so a retried request never pays twice; the
 * destination is kept encrypted with the application key.
 */
public final class Payouts {
  private final Payments payments;

  public Payouts(Payments payments) {
    this.payments = payments;
  }

  /** The destination's last four characters after an ellipsis. */
  public static String destinationHint(String destination) {
    int[] cps = destination.codePoints().toArray();
    int from = Math.max(cps.length - 4, 0);
    return "…" + new String(cps, from, cps.length - from);
  }

  private static <T> T wrapped(Supplier<T> fn) {
    try {
      return fn.get();
    } catch (EgypayException e) {
      throw e;
    } catch (RuntimeException e) {
      throw Store.wrapError(e);
    }
  }

  private Payout findBy(Ctx ctx, String owner, String column, String value) {
    Ctx sctx = payments.in(ctx, owner);
    Row row =
        wrapped(
            () ->
                Store.db(sctx)
                    .table(Store.PAYOUTS)
                    .where("tenant_id", owner)
                    .where(column, value)
                    .first());
    return row == null ? null : Payout.of(row);
  }

  /** The payout with an egypay reference (null when there is none). */
  public Payout find(String reference, Ctx ctx) {
    return findBy(ctx, payments.owner(ctx), "reference", reference);
  }

  private Payout findOrFail(Ctx ctx, String reference) {
    Payout payout = find(reference, ctx);
    if (payout == null) {
      throw EgypayException.notFound("payout `" + reference + "`");
    }
    return payout;
  }

  /**
   * Send a payout through provider. The same idempotency key returns the first payout without
   * calling the provider again (a different amount, currency or destination is
   * idempotency_conflict). A provider error that leaves the outcome unknown keeps the payout
   * pending for sync (and is thrown); a clear refusal marks it failed.
   */
  public Payout send(String provider, PayoutGateway.Request request, Ctx ctx) {
    if (request.amount().minor() <= 0) {
      throw EgypayException.invalidRequest("a payout must be positive");
    }
    if (request.idempotencyKey() == null
        || request.idempotencyKey().isEmpty()
        || request.destination() == null
        || request.destination().isEmpty()) {
      throw EgypayException.invalidRequest("a payout needs a destination and an idempotency key");
    }
    Payments p = payments;
    String owner = p.owner(ctx);
    Driver driver = p.driverFor(owner, provider, ctx);
    DriverConfig config = driver.config();
    PayoutGateway g = p.egypay().payoutGateway(config.driver());
    Crypt crypt = p.egypay().encrypter();

    Payout existing = findBy(ctx, owner, "idempotency_key", request.idempotencyKey());
    if (existing != null) {
      return conflict(crypt, existing, request);
    }

    // As every provider call: refused inside a database transaction, before anything is stored,
    // so a refused send leaves no payout behind.
    driver.outside();
    String reference = "po_" + CheckoutRequest.newReference().substring(4);
    String destination;
    try {
      destination = crypt.encryptString(request.destination());
    } catch (RuntimeException e) {
      throw EgypayException.config("cannot encrypt a payout destination: " + e.getMessage());
    }
    Ctx sctx = p.in(ctx, owner);
    Instant at = Store.now(sctx);
    int inserted =
        wrapped(
            () ->
                Store.db(sctx)
                    .insertOrIgnore(
                        Store.PAYOUTS,
                        Store.values(
                            "tenant_id",
                            owner,
                            "provider",
                            provider,
                            "reference",
                            reference,
                            "idempotency_key",
                            request.idempotencyKey(),
                            "amount_minor",
                            request.amount().minor(),
                            "currency",
                            request.amount().currency(),
                            "method",
                            request.method(),
                            "destination",
                            destination,
                            "destination_hint",
                            destinationHint(request.destination()),
                            "status",
                            "pending",
                            "created_at",
                            at,
                            "updated_at",
                            at)));
    if (inserted == 0) {
      // Lost a race on the idempotency key.
      Payout raced = findBy(ctx, owner, "idempotency_key", request.idempotencyKey());
      if (raced == null) {
        throw EgypayException.idempotencyConflict(request.idempotencyKey());
      }
      return conflict(crypt, raced, request);
    }

    PayoutGateway.Result result = null;
    RuntimeException sendError = null;
    try {
      result = g.send(ctx, config, reference, request);
    } catch (RuntimeException e) {
      sendError = e;
    }
    Map<String, Object> values = new HashMap<>();
    boolean finished = false;
    if (result != null) {
      values.put("status", result.status().wire());
      values.put("provider_reference", result.providerReference());
      values.put("raw", Store.jsonText(result.raw()));
      finished = result.status() != PayoutGateway.Status.PENDING;
    } else if (Payments.ambiguous(sendError)) {
      values.put("last_error", String.valueOf(sendError.getMessage()));
    } else {
      values.put("status", "failed");
      values.put("last_error", String.valueOf(sendError.getMessage()));
    }
    update(ctx, owner, reference, values, finished);
    if (result == null) {
      throw sendError;
    }
    return findOrFail(ctx, reference);
  }

  private static Payout conflict(Crypt crypt, Payout existing, PayoutGateway.Request request) {
    String same;
    try {
      same = crypt.decryptString(existing.destination());
    } catch (RuntimeException e) {
      same = null;
    }
    if (existing.amountMinor() != request.amount().minor()
        || !existing.currency().equals(request.amount().currency())
        || same == null
        || !same.equals(request.destination())) {
      throw EgypayException.idempotencyConflict(request.idempotencyKey());
    }
    return existing;
  }

  /** Change a payout that is still pending (a finished payout never changes again). */
  private void update(
      Ctx ctx, String owner, String reference, Map<String, Object> values, boolean finished) {
    Ctx sctx = payments.in(ctx, owner);
    Instant at = Store.now(sctx);
    if (finished) {
      values.put("completed_at", at);
    }
    values.put("updated_at", at);
    wrapped(
        () ->
            Store.db(sctx)
                .table(Store.PAYOUTS)
                .where("tenant_id", owner)
                .where("reference", reference)
                .where("status", "pending")
                .update(values));
  }

  /**
   * Ask the provider for a pending payout's state and record it (a finished payout never changes
   * again).
   */
  public Payout sync(String reference, Ctx ctx) {
    Payout payout = findOrFail(ctx, reference);
    if (payout.payoutStatus() != PayoutGateway.Status.PENDING) {
      return payout;
    }
    Payments p = payments;
    String owner = p.owner(ctx);
    Driver driver = p.driverFor(owner, payout.provider(), ctx);
    PayoutGateway g = p.egypay().payoutGateway(driver.config().driver());
    driver.outside();
    PayoutGateway.Result result =
        g.status(ctx, driver.config(), payout.reference(), payout.providerReference());
    Map<String, Object> values = new HashMap<>();
    values.put("status", result.status().wire());
    values.put("raw", Store.jsonText(result.raw()));
    update(ctx, owner, reference, values, result.status() != PayoutGateway.Status.PENDING);
    return findOrFail(ctx, reference);
  }
}
