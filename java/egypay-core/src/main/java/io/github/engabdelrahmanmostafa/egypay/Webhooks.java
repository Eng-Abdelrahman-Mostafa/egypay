package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Capabilities;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.Dispute;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Operation;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookAck;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Source;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.store.WebhookReceipt;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Webhooks: verified, stored once (payment_webhook_receipts), then applied or queued. */
public final class Webhooks {
  private Webhooks() {}

  /** A webhook receipt claimed this long ago by a worker that never finished is claimed again. */
  static final long RECEIPT_STALE_SECONDS = 300;

  /** What happened to a webhook. */
  public enum OutcomeKind {
    PROCESSED("processed"),
    AMOUNT_MISMATCH("amount_mismatch"),
    QUEUED("queued"),
    DUPLICATE("duplicate"),
    IGNORED("ignored"),
    REJECTED("rejected"),
    FAILED("failed");

    private final String wire;

    OutcomeKind(String wire) {
      this.wire = wire;
    }

    /** The kind's name (processed, amount_mismatch, …). */
    public String wire() {
      return wire;
    }
  }

  /**
   * What happened to a webhook: its kind, the payment's reference (processed, amount mismatch) or a
   * reason (ignored, rejected, failed).
   */
  public record Outcome(OutcomeKind kind, String reference, String reason) {
    static Outcome of(OutcomeKind kind) {
      return new Outcome(kind, "", "");
    }

    static Outcome withReference(OutcomeKind kind, String reference) {
      return new Outcome(kind, reference, "");
    }

    static Outcome withReason(OutcomeKind kind, String reason) {
      return new Outcome(kind, "", reason);
    }
  }

  /** The HTTP answer to a webhook and what happened to it. */
  public record Response(int status, String contentType, String body, Outcome outcome) {}

  /** How many receipts a retry tried and how many succeeded. */
  public record Retry(long tried, long succeeded) {}

  private static String rejectReason(Throwable error) {
    if (!(error instanceof EgypayException e)) {
      return String.valueOf(error.getMessage());
    }
    return switch (e.code()) {
      case UNKNOWN_DRIVER -> "unknown payment driver";
      case NOT_CONFIGURED -> "payment driver not configured";
      case MISSING_SIGNATURE -> "missing signature";
      case INVALID_SIGNATURE -> "invalid signature";
      case STALE_CALLBACK -> "stale callback";
      default -> e.getMessage();
    };
  }

  private static int webhookStatus(Throwable error) {
    return error instanceof EgypayException e ? e.webhookStatus() : 500;
  }

  private static Response reject(
      Payments p, Ctx ctx, String provider, String owner, Throwable error) {
    int status = webhookStatus(error);
    String reason = rejectReason(error);
    Egypay e = p.egypay();
    e.log()
        .warn(
            "egypay webhook rejected",
            Map.of("provider", provider, "tenant", owner, "status", status, "reason", reason));
    e.dispatchLogged(
        Tenancy.withTenant(ctx, owner),
        new EgypayEvent.WebhookRejected(provider, owner, reason, status));
    return new Response(
        status,
        "application/json",
        JsonCodec.encode(Json.obj("error", reason)),
        Outcome.withReason(OutcomeKind.REJECTED, reason));
  }

  private record Verified(WebhookAck ack, WebhookEvent event) {}

  static Response handleWebhook(Payments p, Ctx ctx, String provider, IncomingRequest request) {
    String owner = p.owner(ctx);
    Verified verified;
    try {
      verified = verify(p, ctx, owner, provider, request);
    } catch (RuntimeException error) {
      return reject(p, ctx, provider, owner, error);
    }
    return receive(p, ctx, owner, provider, "route", verified.ack(), verified.event());
  }

  static Response handleAnyWebhook(Payments p, Ctx ctx, IncomingRequest request) {
    String owner = p.owner(ctx);
    Config config = p.egypay().config();
    List<String> candidates =
        config.callbackGateways.isEmpty() ? config.driverNames() : config.callbackGateways;
    List<Map.Entry<String, Verified>> found = new ArrayList<>();
    for (String name : candidates) {
      // The header pre-filter only skips work; acceptance still needs a verified signature.
      boolean claims;
      try {
        claims = p.driverFor(owner, name, ctx).claimsWebhook(request);
      } catch (RuntimeException e) {
        continue;
      }
      if (!claims) {
        continue;
      }
      try {
        found.add(Map.entry(name, verify(p, ctx, owner, name, request)));
      } catch (RuntimeException e) {
        // not this gateway's
      }
    }
    if (found.size() != 1) {
      String driver = found.size() > 1 ? "several gateways (ambiguous)" : "no gateway";
      return reject(p, ctx, "", owner, EgypayException.invalidSignature(driver));
    }
    Map.Entry<String, Verified> only = found.get(0);
    return receive(
        p, ctx, owner, only.getKey(), "callback", only.getValue().ack(), only.getValue().event());
  }

  private static Verified verify(
      Payments p, Ctx ctx, String owner, String provider, IncomingRequest request) {
    Driver driver = p.driverFor(owner, provider, ctx);
    WebhookEvent event = driver.verifyWebhook(request, ctx);
    long tolerance = driver.webhookTolerance(p.egypay().config().webhook.tolerance);
    if (tolerance > 0 && event.signedAt() != null) {
      long diff = Math.abs(ctx.unixNow() - event.signedAt());
      if (diff > tolerance) {
        throw EgypayException.staleCallback(driver.config().driver());
      }
    }
    return new Verified(driver.webhookAck(), event);
  }

  private static Response failed(Throwable error) {
    return new Response(
        500,
        "application/json",
        "{\"error\":\"processing failed\"}",
        Outcome.withReason(OutcomeKind.FAILED, String.valueOf(error.getMessage())));
  }

  private static Response receive(
      Payments p,
      Ctx ctx,
      String owner,
      String provider,
      String format,
      WebhookAck ack,
      WebhookEvent event) {
    Egypay e = p.egypay();
    String tenant = owner;
    Ctx sctx = p.in(ctx, owner);
    boolean fresh;
    WebhookReceipt receipt;
    try {
      fresh = Store.insertReceipt(sctx, tenant, provider, event, format);
      receipt = Store.findReceipt(sctx, tenant, provider, event.eventKey());
      if (receipt == null) {
        throw EgypayException.notFound("webhook receipt");
      }
    } catch (RuntimeException error) {
      e.log()
          .error(
              "egypay could not store a webhook receipt",
              Map.of("provider", provider, "error", String.valueOf(error.getMessage())));
      return failed(error);
    }
    e.dispatchLogged(
        Tenancy.withTenant(ctx, tenant),
        new EgypayEvent.WebhookReceived(provider, tenant, event, !fresh));

    if (!fresh && (receipt.status().equals("processed") || receipt.status().equals("ignored"))) {
      return respond(ack, Outcome.of(OutcomeKind.DUPLICATE));
    }
    Config config = e.config();
    if (config.webhook.queue) {
      JobDispatcher queue = e.queue();
      if (queue != null) {
        // A repeat of an unprocessed event queues again: the job's claim lets one run.
        try {
          queue.dispatchWebhook(
              ctx,
              new JobDispatcher.ProcessWebhook(receipt.id(), tenant),
              config.webhook.queueName);
        } catch (RuntimeException error) {
          return failed(error);
        }
        return respond(ack, Outcome.of(OutcomeKind.QUEUED));
      }
    }
    try {
      return respond(ack, process(p, ctx, receipt));
    } catch (RuntimeException error) {
      return failed(error);
    }
  }

  private static Response respond(WebhookAck ack, Outcome o) {
    return new Response(ack.status(), ack.contentType(), ack.body(), o);
  }

  static Outcome processReceipt(Payments p, Ctx ctx, long id) {
    String owner = p.owner(ctx);
    WebhookReceipt receipt = Store.findReceiptId(p.in(ctx, owner), id);
    if (receipt == null) {
      throw EgypayException.notFound("webhook receipt #" + id);
    }
    if (receipt.status().equals("processed") || receipt.status().equals("ignored")) {
      return Outcome.of(OutcomeKind.DUPLICATE);
    }
    return process(p, ctx, receipt);
  }

  private static Outcome process(Payments p, Ctx ctx, WebhookReceipt receipt) {
    String owner = receipt.tenantId();
    Ctx sctx = p.in(ctx, owner);
    boolean claimed = Store.claimReceipt(sctx, receipt.id(), RECEIPT_STALE_SECONDS);
    // Another delivery (or worker) is processing it, or already did.
    if (!claimed) {
      return Outcome.of(OutcomeKind.DUPLICATE);
    }
    Outcome result;
    try {
      result = processInner(p, ctx, owner, receipt);
    } catch (RuntimeException error) {
      p.egypay()
          .log()
          .error(
              "egypay webhook processing failed",
              Map.of(
                  "provider", receipt.provider(),
                  "receipt", Long.toString(receipt.id()),
                  "error", String.valueOf(error.getMessage())));
      Store.markReceipt(sctx, receipt.id(), "failed", null, String.valueOf(error.getMessage()));
      throw error;
    }
    switch (result.kind()) {
      case PROCESSED ->
          Store.markReceipt(sctx, receipt.id(), "processed", result.reference(), null);
      case AMOUNT_MISMATCH ->
          Store.markReceipt(sctx, receipt.id(), "processed", result.reference(), "amount mismatch");
      case IGNORED -> Store.markReceipt(sctx, receipt.id(), "ignored", null, result.reason());
      default -> {}
    }
    return result;
  }

  private static Outcome processInner(Payments p, Ctx ctx, String owner, WebhookReceipt receipt) {
    WebhookEvent event = Store.receiptEvent(receipt);
    Ctx sctx = p.in(ctx, owner);
    PaymentTransaction payment =
        Store.findForProvider(
            sctx,
            receipt.tenantId(),
            receipt.provider(),
            event.reference(),
            event.providerReference(),
            event.transactionId());
    if (payment == null) {
      return Outcome.withReason(
          OutcomeKind.IGNORED, "no payment of this owner and provider matches the webhook");
    }
    if ("dispute".equals(event.kind())) {
      return dispute(p, ctx, owner, payment, event);
    }
    Driver driver = p.driverFor(owner, receipt.provider(), ctx);
    Capabilities caps = driver.capabilities();
    // A refund or void event carries the refund's amount, not the payment's totals: when the
    // provider can be asked, its inquiry settles the totals instead. An event that asks for the
    // merchant's completion call goes through the inquiry, which completes it once.
    boolean trustPayload =
        caps.signatureCoversOutcome()
            && event.completion() == null
            && ("payment".equals(event.kind()) || !caps.supports(Operation.INQUIRE));
    Payments.Applied result;
    if (trustPayload) {
      Update u = Update.fromWebhook(event);
      u.policy = driver.config().amountPolicy();
      result = p.apply(ctx, owner, payment.id(), u);
      // A paid payment that asked to save the card, on a webhook without a card: the driver's
      // inquiry is where it finds the card (best effort).
      Cards.lookUpCard(p, ctx, owner, event, driver, result);
    } else {
      // The signature proves who sent it, not what happened: ask the provider, with the ids the
      // (verified) callback carries.
      payment = p.rememberIds(ctx, payment, event.providerReference(), event.transactionId());
      result = p.syncPayment(ctx, payment);
    }
    String reference = result.payment() == null ? "" : result.payment().reference();
    return result.mismatch()
        ? Outcome.withReference(OutcomeKind.AMOUNT_MISMATCH, reference)
        : Outcome.withReference(OutcomeKind.PROCESSED, reference);
  }

  private static Outcome dispute(
      Payments p, Ctx ctx, String owner, PaymentTransaction payment, WebhookEvent event) {
    if (event.dispute() == null) {
      return Outcome.withReason(OutcomeKind.IGNORED, "a dispute event without a dispute");
    }
    Dispute d = event.dispute();
    String note = "dispute " + d.id() + " " + d.state();
    Ctx sctx = p.in(ctx, owner);
    Status status = payment.status();
    Store.run(
        sctx,
        () -> {
          Store.recordEvent(
              sctx,
              payment.id(),
              status,
              status,
              Source.WEBHOOK,
              event.rawStatus(),
              note,
              event.raw());
          Store.flagReview(sctx, payment.id(), "dispute: " + d.id() + " (" + d.state() + ")");
        });
    PaymentTransaction updated = null;
    try {
      updated = Store.findId(sctx, payment.id());
    } catch (RuntimeException e) {
      // the payment as it was
    }
    p.egypay()
        .dispatchLogged(
            Tenancy.withTenant(ctx, owner),
            new EgypayEvent.PaymentDisputed(
                updated == null ? payment : updated, d, event.amount()));
    return Outcome.withReference(OutcomeKind.PROCESSED, payment.reference());
  }

  static Retry retryWebhooks(Payments p, Ctx ctx, long olderThanMs, int limit, long maxAttempts) {
    String owner = p.owner(ctx);
    Instant before = Store.now(ctx).minusMillis(olderThanMs);
    List<WebhookReceipt> receipts =
        Store.retryableReceipts(p.in(ctx, owner), owner, before, limit, maxAttempts);
    long succeeded = 0;
    for (WebhookReceipt receipt : receipts) {
      try {
        process(p, ctx, receipt);
        succeeded++;
      } catch (RuntimeException e) {
        // counted as not succeeded
      }
    }
    return new Retry(receipts.size(), succeeded);
  }
}
