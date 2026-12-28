package io.github.engabdelrahmanmostafa.egypay.store;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Query;
import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Payment intents, their attempts, and the exchange rates locked for them. */
public final class Intents {
  private Intents() {}

  /** The table of exchange rates locked for intents. */
  public static final String QUOTES = "payment_fx_quotes";

  /** The table of routing rules, one row per rule. */
  public static final String ROUTING_RULES = "payment_routing_rules";

  private static PaymentIntent intentOf(Row row) {
    String currency = Money.parseCurrency(row.text("currency", ""));
    Json metadata = Store.decodeStored(row.get("metadata"));
    String template = row.text("options");
    return new PaymentIntent(
        row.longValue("id"),
        row.text("tenant_id", ""),
        row.text("reference", ""),
        row.text("idempotency_key"),
        new Money(row.longValue("amount_minor"), currency),
        row.text("status", ""),
        row.text("description"),
        Store.decodeStored(row.get("customer")),
        Store.decodeStored(row.get("items")),
        metadata instanceof Json.Obj o ? o : Json.obj(),
        row.text("beneficiary_id", ""),
        row.longOrNull("paid_transaction_id"),
        row.instant("paid_at"),
        row.instant("created_at"),
        row.instant("updated_at"),
        row.text("rules_hash"),
        row.text("country"),
        template == null ? "" : template,
        row.text("routing_decision"),
        row.text("context"),
        row.text("fingerprint"));
  }

  /** Insert an open intent; null when the reference or idempotency key is taken. */
  public static PaymentIntent insertIntent(Ctx ctx, NewIntent n) {
    Instant at = Store.now(ctx);
    int inserted =
        Store.db(ctx)
            .insertOrIgnore(
                Store.INTENTS,
                Store.values(
                    "tenant_id", n.tenantId(),
                    "reference", n.reference(),
                    "idempotency_key", n.idempotencyKey(),
                    "fingerprint", n.fingerprint(),
                    "amount_minor", n.amount().minor(),
                    "currency", n.amount().currency(),
                    "status", "open",
                    "description", n.description(),
                    "customer", Store.jsonText(n.customer()),
                    "items", Store.jsonText(n.items()),
                    "metadata", Store.jsonText(n.metadata() == null ? Json.obj() : n.metadata()),
                    "options", Store.jsonText(n.template()),
                    "beneficiary_id", n.beneficiaryId(),
                    "created_at", at,
                    "updated_at", at));
    if (inserted == 0) {
      return null;
    }
    return findIntent(ctx, n.tenantId(), n.reference());
  }

  private static PaymentIntent firstIntent(Query q) {
    Row row = q.first();
    return row == null ? null : intentOf(row);
  }

  /** The intent of owner tenantId with reference (null when there is none). */
  public static PaymentIntent findIntent(Ctx ctx, String tenantId, String reference) {
    return firstIntent(
        Store.db(ctx)
            .table(Store.INTENTS)
            .where("tenant_id", tenantId)
            .where("reference", reference));
  }

  /** The intent with id (null when there is none). */
  public static PaymentIntent findIntentId(Ctx ctx, long id) {
    return firstIntent(Store.db(ctx).table(Store.INTENTS).where("id", id));
  }

  /** The intent of owner tenantId with an idempotency key. */
  public static PaymentIntent findIntentByKey(Ctx ctx, String tenantId, String key) {
    return firstIntent(
        Store.db(ctx)
            .table(Store.INTENTS)
            .where("tenant_id", tenantId)
            .where("idempotency_key", key));
  }

  /** Read the intent with id under a row lock (call it inside a transaction). */
  public static PaymentIntent lockIntent(Ctx ctx, long id) {
    PaymentIntent intent =
        firstIntent(Store.db(ctx).table(Store.INTENTS).where("id", id).lockForUpdate());
    if (intent == null) {
      throw EgypayException.notFound("payment intent #" + id);
    }
    return intent;
  }

  /**
   * Record transactionId as the attempt that paid intent id, unless another attempt already did (a
   * conditional update, so concurrent attempts can't both win); whether this one won.
   */
  public static boolean claimIntentPaid(Ctx ctx, long id, long transactionId) {
    Instant at = Store.now(ctx);
    int n =
        Store.db(ctx)
            .table(Store.INTENTS)
            .where("id", id)
            .whereNull("paid_transaction_id")
            .update(
                Store.values(
                    "status", "paid",
                    "paid_transaction_id", transactionId,
                    "paid_at", at,
                    "updated_at", at));
    return n > 0;
  }

  /** Update the intent (and its updated_at). */
  public static void updateIntent(Ctx ctx, long id, Map<String, ?> values) {
    Map<String, Object> v = new LinkedHashMap<>(values);
    v.put("updated_at", Store.now(ctx));
    Store.db(ctx).table(Store.INTENTS).where("id", id).update(v);
  }

  /**
   * Store a routing plan on intent id unless one is stored already (the first one wins), then read
   * the intent back.
   */
  public static PaymentIntent storePlan(
      Ctx ctx, long id, String plan, String rulesHash, String country, String routingContext) {
    Store.db(ctx)
        .table(Store.INTENTS)
        .where("id", id)
        .whereNull("routing_decision")
        .update(
            Store.values(
                "routing_decision", plan,
                "rules_hash", rulesHash,
                "country", country,
                "context", routingContext,
                "updated_at", Store.now(ctx)));
    return findIntentId(ctx, id);
  }

  /** The attempts of intent id, oldest first. */
  public static List<PaymentTransaction> intentAttempts(Ctx ctx, long intentId) {
    List<PaymentTransaction> out = new ArrayList<>();
    for (Row row :
        Store.db(ctx).table(Store.TRANSACTIONS).where("intent_id", intentId).orderBy("id").get()) {
      out.add(Store.paymentOf(row));
    }
    return out;
  }

  private static Quote quoteOf(Row row) {
    Instant expires = row.instant("expires_at");
    return new Quote(
        row.longValue("id"),
        row.text("tenant_id", ""),
        row.text("reference", ""),
        row.longValue("intent_id"),
        row.longValue("generation"),
        row.longValue("base_minor"),
        row.text("base_currency", ""),
        row.text("presentment_currency", ""),
        row.text("rate", ""),
        row.text("per", ""),
        row.text("rate_date"),
        row.text("rate_provider", ""),
        row.text("rounding", ""),
        row.longValue("markup_bps"),
        expires == null ? Instant.EPOCH : expires);
  }

  private static Quote firstQuote(Query q) {
    Row row = q.first();
    return row == null ? null : quoteOf(row);
  }

  /** The newest quote of intent id into currency (null when there is none). */
  public static Quote latestQuote(Ctx ctx, String tenantId, long intentId, String currency) {
    return firstQuote(
        Store.db(ctx)
            .table(QUOTES)
            .where("tenant_id", tenantId)
            .where("intent_id", intentId)
            .where("presentment_currency", currency)
            .orderByDesc("generation"));
  }

  /**
   * Store a quote unless one of the same generation exists (a concurrent request's quote wins),
   * then read the stored one back.
   */
  public static Quote insertQuote(Ctx ctx, Quote q) {
    Database db = Store.db(ctx);
    Instant at = Store.now(ctx);
    db.insertOrIgnore(
        QUOTES,
        Store.values(
            "tenant_id", q.tenantId(),
            "reference", q.reference(),
            "intent_id", q.intentId(),
            "generation", q.generation(),
            "base_minor", q.baseMinor(),
            "base_currency", q.baseCurrency(),
            "presentment_currency", q.presentmentCurrency(),
            "rate", q.rate(),
            "per", q.per(),
            "rate_date", q.rateDate(),
            "rate_provider", q.rateProvider(),
            "rounding", q.rounding(),
            "markup_bps", q.markupBps(),
            "expires_at", q.expiresAt(),
            "created_at", at,
            "updated_at", at));
    return firstQuote(
        db.table(QUOTES)
            .where("tenant_id", q.tenantId())
            .where("intent_id", q.intentId())
            .where("presentment_currency", q.presentmentCurrency())
            .where("generation", q.generation()));
  }

  /** Record the base-currency amount of a refund (once). */
  public static void setRefundBase(Ctx ctx, long id, long baseMinor) {
    Store.db(ctx)
        .table(Store.REFUNDS)
        .where("id", id)
        .whereNull("base_amount_minor")
        .update(Store.values("base_amount_minor", baseMinor));
  }
}
