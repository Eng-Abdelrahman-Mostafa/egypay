package io.github.engabdelrahmanmostafa.egypay.store;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Query;
import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.db.Transactions;
import io.github.engabdelrahmanmostafa.egypay.gateway.Action;
import io.github.engabdelrahmanmostafa.egypay.gateway.CardToken;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.Dispute;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * egypay's persistence: the payment tables' rows and the operations the payment service runs on
 * them.
 *
 * <p>Every method runs its queries on the database the context carries ({@link Ctx#db()}); inside
 * {@link #transaction} the queries join the transaction. Every timestamp is taken from {@link
 * #now(Ctx)}, so a test clock moves the whole store.
 */
public final class Store {
  private Store() {}

  /** The payment tables. */
  public static final String TRANSACTIONS = "payment_transactions";

  public static final String EVENTS = "payment_transaction_events";
  public static final String REFUNDS = "payment_refunds";
  public static final String RECEIPTS = "payment_webhook_receipts";
  public static final String OUTBOX = "payment_outbox";
  public static final String INTENTS = "payment_intents";
  public static final String SAVED_CARDS = "payment_saved_cards";
  public static final String PAYOUTS = "payment_payouts";

  /**
   * How many times a transaction runs when the database cancels it (deadlock, lock timeout, busy).
   */
  public static final int ATTEMPTS = Database.ATTEMPTS;

  /** Column values to write, in order (null values are written as NULL). */
  public static Map<String, Object> values(Object... keysAndValues) {
    if (keysAndValues.length % 2 != 0) {
      throw new IllegalArgumentException("values takes key/value pairs");
    }
    Map<String, Object> out = new LinkedHashMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      out.put((String) keysAndValues[i], keysAndValues[i + 1]);
    }
    return out;
  }

  /** The database the context carries. */
  public static Database db(Ctx ctx) {
    if (ctx.db() == null) {
      throw EgypayException.framework("egypay has no database connection");
    }
    return ctx.db();
  }

  /** The store's clock. */
  public static Instant now(Ctx ctx) {
    return ctx.now();
  }

  /** Whether code runs inside a database transaction (provider calls are refused there). */
  public static boolean inTransaction(Ctx ctx) {
    return ctx.db() != null ? ctx.db().inTransaction() : Transactions.inTransaction();
  }

  /**
   * Run fn in a transaction on the context's database; queries made in fn join it. A transaction
   * the database cancels runs again from the start (up to {@link #ATTEMPTS} times); nested, fn runs
   * once as a savepoint and the outermost transaction retries.
   */
  public static <T> T transaction(Ctx ctx, Callable<T> fn) {
    return db(ctx).transaction(fn);
  }

  /** {@link #transaction} for work without a result. */
  public static void run(Ctx ctx, Database.Work work) {
    db(ctx).run(work);
  }

  /** A database error as a gateway {@code database} error (egypay errors pass through). */
  public static EgypayException wrapError(Throwable error) {
    return Database.wrap(error);
  }

  /** The JSON text of value (null for null or JSON null). */
  public static String jsonText(Object value) {
    if (value == null || value == Json.NULL) {
      return null;
    }
    return JsonCodec.encode(value);
  }

  /** A stored JSON column decoded ({@code Json.NULL} when empty or not JSON). */
  public static Json decodeStored(Object value) {
    if (value == null) {
      return Json.NULL;
    }
    if (value instanceof Json j) {
      return j;
    }
    String text = Database.toText(value);
    if (text == null || text.isEmpty()) {
      return Json.NULL;
    }
    Optional<Json> decoded = JsonCodec.tryDecode(text);
    return decoded.orElse(Json.NULL);
  }

  private static String storedJsonText(Object value) {
    return value == null ? null : Database.toText(value);
  }

  // ------------------------------------------------------------------------------------------
  // Transactions

  private static Money moneyOf(Object minor, Object currency) {
    if (minor == null || currency == null) {
      return null;
    }
    try {
      return new Money(Database.toLong(minor), Money.parseCurrency(Database.toText(currency)));
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static Method storedMethod(Object value) {
    Json decoded = decodeStored(value);
    if (decoded == Json.NULL) {
      return null;
    }
    try {
      return Method.parse(decoded);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static Action storedAction(Object value) {
    Json decoded = decodeStored(value);
    if (decoded == Json.NULL) {
      return null;
    }
    try {
      return Action.parse(decoded);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** A payment_transactions row as a payment. */
  public static PaymentTransaction paymentOf(Row row) {
    String currency;
    try {
      currency = Money.parseCurrency(row.text("currency", ""));
    } catch (EgypayException e) {
      throw e;
    } catch (RuntimeException e) {
      throw EgypayException.framework(String.valueOf(e.getMessage()), e);
    }
    Status status;
    try {
      status = Status.parse(row.text("status", ""));
    } catch (RuntimeException e) {
      throw EgypayException.framework(
          "unknown stored payment status `" + row.text("status") + "`", e);
    }
    Json metadata = decodeStored(row.get("metadata"));
    Long paidMinor = row.longOrNull("paid_minor");
    return new PaymentTransaction(
        row.longValue("id"),
        row.text("tenant_id", ""),
        row.text("provider", ""),
        row.text("driver", ""),
        row.text("reference", ""),
        row.text("provider_reference"),
        row.text("transaction_id"),
        row.text("idempotency_key"),
        new Money(row.longValue("amount_minor"), currency),
        new Money(row.longValue("refunded_minor"), currency),
        status,
        row.text("raw_status"),
        storedMethod(row.get("method")),
        row.text("description"),
        storedAction(row.get("action")),
        decodeStored(row.get("customer")),
        metadata instanceof Json.Obj o ? o : Json.obj(),
        decodeStored(row.get("raw_request")),
        decodeStored(row.get("raw_response")),
        row.text("last_error"),
        row.instant("authorized_at"),
        row.instant("paid_at"),
        row.instant("failed_at"),
        row.instant("refunded_at"),
        row.instant("voided_at"),
        row.instant("expired_at"),
        row.instant("cancelled_at"),
        row.instant("created_at"),
        row.instant("updated_at"),
        row.longOrNull("intent_id"),
        row.text("collector", ""),
        row.text("beneficiary_id", ""),
        row.text("mirror_of"),
        row.bool("needs_review"),
        row.text("review_reason"),
        paidMinor == null ? null : new Money(paidMinor, currency),
        moneyOf(row.get("base_amount_minor"), row.get("base_currency")),
        row.longOrNull("fx_quote_id"),
        row.text("routing_rule"),
        moneyOf(row.get("settled_minor"), row.get("settled_currency")),
        row.text("payer_country"),
        moneyOf(row.get("customer_paid_minor"), row.get("customer_paid_currency")),
        row.instant("completion_requested_at"),
        row.text("fingerprint"));
  }

  private static final DateTimeFormatter SECONDS =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

  /** Go's RFC 3339 with nanoseconds: no fraction when it is zero, trailing zeros trimmed. */
  public static String rfc3339Nano(Instant at) {
    LocalDateTime t = LocalDateTime.ofInstant(at, ZoneOffset.UTC);
    String head = SECONDS.format(t);
    int nanos = t.getNano();
    if (nanos == 0) {
      return head + "Z";
    }
    String fraction = String.format("%09d", nanos).replaceAll("0+$", "");
    return head + "." + fraction + "Z";
  }

  /** Reserve a pending row; its id, or null when the reference or idempotency key is taken. */
  public static Long insertTransaction(Ctx ctx, NewTransaction n) {
    Database db = db(ctx);
    Instant at = now(ctx);
    Map<String, Object> v =
        values(
            "tenant_id", n.tenantId(),
            "provider", n.provider(),
            "driver", n.driver(),
            "reference", n.reference(),
            "idempotency_key", n.idempotencyKey(),
            "fingerprint", n.fingerprint(),
            "amount_minor", n.amount().minor(),
            "refunded_minor", 0L,
            "currency", n.amount().currency(),
            "status", "pending",
            "method", n.method() == null ? null : jsonText(n.method()),
            "description", n.description(),
            "customer", jsonText(n.customer()),
            "metadata", jsonText(n.metadata() == null ? Json.obj() : n.metadata()),
            "intent_id", n.intentId(),
            "collector", "",
            "beneficiary_id", n.beneficiaryId(),
            "needs_review", false,
            "created_at", at,
            "updated_at", at);
    if (n.baseAmount() != null) {
      v.put("base_amount_minor", n.baseAmount().minor());
      v.put("base_currency", n.baseAmount().currency());
    }
    if (n.fxQuoteId() != null) {
      v.put("fx_quote_id", n.fxQuoteId());
    }
    if (n.routingRule() != null) {
      v.put("routing_rule", n.routingRule());
    }
    if (db.insertOrIgnore(TRANSACTIONS, v) == 0) {
      return null;
    }
    Row row =
        db.table(TRANSACTIONS)
            .where("tenant_id", n.tenantId())
            .where("reference", n.reference())
            .first("id");
    return row == null ? null : row.longValue("id");
  }

  private static PaymentTransaction first(Query q) {
    Row row = q.first();
    return row == null ? null : paymentOf(row);
  }

  /** The payment of owner tenantId with reference (null when there is none). */
  public static PaymentTransaction find(Ctx ctx, String tenantId, String reference) {
    return first(
        db(ctx).table(TRANSACTIONS).where("tenant_id", tenantId).where("reference", reference));
  }

  /** The payment with id (null when there is none). */
  public static PaymentTransaction findId(Ctx ctx, long id) {
    return first(db(ctx).table(TRANSACTIONS).where("id", id));
  }

  /** Read the payment with id under a row lock (call it inside {@link #transaction}). */
  public static PaymentTransaction lock(Ctx ctx, long id) {
    PaymentTransaction p = first(db(ctx).table(TRANSACTIONS).where("id", id).lockForUpdate());
    if (p == null) {
      throw EgypayException.notFound("payment transaction #" + id);
    }
    return p;
  }

  /** The payment of owner tenantId with an idempotency key. */
  public static PaymentTransaction findByIdempotencyKey(Ctx ctx, String tenantId, String key) {
    return first(
        db(ctx).table(TRANSACTIONS).where("tenant_id", tenantId).where("idempotency_key", key));
  }

  /**
   * The payment a provider names: by reference, then the provider's payment id, then its
   * transaction id, among owner tenantId's own payments on provider.
   */
  public static PaymentTransaction findForProvider(
      Ctx ctx,
      String tenantId,
      String provider,
      String reference,
      String providerReference,
      String transactionId) {
    Database db = db(ctx);
    String[][] tries = {
      {"reference", reference},
      {"provider_reference", providerReference},
      {"transaction_id", transactionId}
    };
    for (String[] t : tries) {
      if (t[1] == null || t[1].isEmpty()) {
        continue;
      }
      PaymentTransaction found =
          first(
              db.table(TRANSACTIONS)
                  .where("tenant_id", tenantId)
                  .where("provider", provider)
                  .where("collector", "")
                  .where(t[0], t[1]));
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static Map<String, Object> withUpdatedAt(Map<String, ?> values, Instant at) {
    Map<String, Object> out = new LinkedHashMap<>(values);
    out.put("updated_at", at);
    return out;
  }

  /**
   * Update the payment only while its status is still from; false when another writer moved it
   * first.
   */
  public static boolean updateIfStatus(Ctx ctx, long id, Status from, Map<String, ?> values) {
    int n =
        db(ctx)
            .table(TRANSACTIONS)
            .where("id", id)
            .where("status", from.wire())
            .update(withUpdatedAt(values, now(ctx)));
    return n == 1;
  }

  /** Claim the right to ask the provider to complete an open payment (once per staleSeconds). */
  public static boolean claimCompletion(Ctx ctx, long id, long staleSeconds) {
    Instant at = now(ctx);
    Instant stale = at.minusSeconds(staleSeconds);
    int n =
        db(ctx)
            .table(TRANSACTIONS)
            .where("id", id)
            .whereIn("status", List.of("pending", "requires_action"))
            .where(
                q ->
                    q.whereNull("completion_requested_at")
                        .orWhere("completion_requested_at", "<", stale))
            .update(values("completion_requested_at", at, "updated_at", at));
    return n == 1;
  }

  /** Update the payment (and its updated_at). */
  public static void update(Ctx ctx, long id, Map<String, ?> values) {
    db(ctx).table(TRANSACTIONS).where("id", id).update(withUpdatedAt(values, now(ctx)));
  }

  /** Remove the payment and its history. */
  public static void remove(Ctx ctx, long id) {
    Database db = db(ctx);
    db.table(EVENTS).where("payment_transaction_id", id).delete();
    db.table(TRANSACTIONS).where("id", id).delete();
  }

  /** Remove the payment that holds an idempotency key. */
  public static void removeByIdempotencyKey(Ctx ctx, String tenantId, String key) {
    PaymentTransaction p = findByIdempotencyKey(ctx, tenantId, key);
    if (p != null) {
      remove(ctx, p.id());
    }
  }

  /** Move the payment's updated_at to now. */
  public static void touch(Ctx ctx, long id) {
    update(ctx, id, Map.of());
  }

  /** Mark the payment for a person to look at. */
  public static void flagReview(Ctx ctx, long id, String reason) {
    update(ctx, id, values("needs_review", true, "review_reason", reason));
  }

  /** Open payments last touched before before and created after notBefore (oldest first). */
  public static List<PaymentTransaction> staleOpen(
      Ctx ctx, Instant before, Instant notBefore, int limit, String tenantId) {
    Query q =
        db(ctx)
            .table(TRANSACTIONS)
            .whereIn("status", List.of("pending", "requires_action"))
            .where("updated_at", "<", before)
            .where("created_at", ">", notBefore)
            .where("collector", "");
    if (tenantId != null) {
      q.where("tenant_id", tenantId);
    }
    List<PaymentTransaction> out = new ArrayList<>();
    for (Row row : q.orderBy("updated_at").orderBy("id").limit(limit).get()) {
      out.add(paymentOf(row));
    }
    return out;
  }

  // ------------------------------------------------------------------------------------------
  // History

  private static TransactionEvent eventOf(Row row) {
    return new TransactionEvent(
        row.longValue("id"),
        row.text("tenant_id", ""),
        row.longValue("payment_transaction_id"),
        row.text("from_status"),
        row.text("to_status", ""),
        row.text("source", ""),
        row.text("raw_status"),
        row.text("note"),
        storedJsonText(row.get("payload")),
        row.instant("created_at"));
  }

  /** Append a history row; its id. */
  public static long recordEvent(
      Ctx ctx,
      long id,
      Status from,
      Status to,
      Source source,
      String rawStatus,
      String note,
      Object payload) {
    Database db = db(ctx);
    Row owner = db.table(TRANSACTIONS).where("id", id).first("tenant_id");
    return db.insertGetId(
        EVENTS,
        values(
            "tenant_id",
            owner == null ? "" : owner.text("tenant_id", ""),
            "payment_transaction_id",
            id,
            "from_status",
            from == null ? null : from.wire(),
            "to_status",
            to.wire(),
            "source",
            source.wire(),
            "raw_status",
            rawStatus,
            "note",
            note,
            "payload",
            jsonText(payload),
            "created_at",
            now(ctx)));
  }

  /** A payment's history, oldest first. */
  public static List<TransactionEvent> history(Ctx ctx, long id) {
    List<TransactionEvent> out = new ArrayList<>();
    for (Row row : db(ctx).table(EVENTS).where("payment_transaction_id", id).orderBy("id").get()) {
      out.add(eventOf(row));
    }
    return out;
  }

  // ------------------------------------------------------------------------------------------
  // Refunds

  private static PaymentRefund refundOf(Row row) {
    return new PaymentRefund(
        row.longValue("id"),
        row.longValue("payment_transaction_id"),
        row.text("tenant_id", ""),
        row.text("refund_reference", ""),
        row.text("idempotency_key"),
        row.longValue("amount_minor"),
        row.text("currency", ""),
        row.text("status", ""),
        row.text("reason"),
        row.text("provider_id"),
        storedJsonText(row.get("raw")),
        row.text("last_error"),
        row.instant("created_at"),
        row.instant("updated_at"),
        row.longOrNull("base_amount_minor"));
  }

  /** Reserve a pending refund; null when the refund reference is already taken. */
  public static PaymentRefund insertRefund(
      Ctx ctx,
      PaymentTransaction p,
      String refundReference,
      String idempotencyKey,
      Money amount,
      String reason) {
    Instant at = now(ctx);
    int inserted =
        db(ctx)
            .insertOrIgnore(
                REFUNDS,
                values(
                    "payment_transaction_id",
                    p.id(),
                    "tenant_id",
                    p.tenantId(),
                    "refund_reference",
                    refundReference,
                    "idempotency_key",
                    idempotencyKey,
                    "amount_minor",
                    amount.minor(),
                    "currency",
                    amount.currency(),
                    "status",
                    "pending",
                    "reason",
                    reason,
                    "created_at",
                    at,
                    "updated_at",
                    at));
    if (inserted == 0) {
      return null;
    }
    return findRefund(ctx, p.tenantId(), refundReference);
  }

  /** Owner tenantId's refund with a refund reference (null when there is none). */
  public static PaymentRefund findRefund(Ctx ctx, String tenantId, String refundReference) {
    Row row =
        db(ctx)
            .table(REFUNDS)
            .where("tenant_id", tenantId)
            .where("refund_reference", refundReference)
            .first();
    return row == null ? null : refundOf(row);
  }

  /** A payment's refunds, oldest first. */
  public static List<PaymentRefund> refundsOf(Ctx ctx, long paymentId) {
    List<PaymentRefund> out = new ArrayList<>();
    for (Row row :
        db(ctx).table(REFUNDS).where("payment_transaction_id", paymentId).orderBy("id").get()) {
      out.add(refundOf(row));
    }
    return out;
  }

  /** Update a refund (and its updated_at). */
  public static void updateRefund(Ctx ctx, long id, Map<String, ?> values) {
    db(ctx).table(REFUNDS).where("id", id).update(withUpdatedAt(values, now(ctx)));
  }

  // ------------------------------------------------------------------------------------------
  // Webhook receipts

  private static WebhookReceipt receiptOf(Row row) {
    String event = storedJsonText(row.get("event"));
    return new WebhookReceipt(
        row.longValue("id"),
        row.text("tenant_id", ""),
        row.text("provider", ""),
        row.text("event_key", ""),
        row.text("status", ""),
        row.text("reference"),
        row.longValue("attempts"),
        event == null ? "" : event,
        row.text("last_error"),
        row.instant("processed_at"),
        row.instant("created_at"),
        row.instant("updated_at"),
        row.instant("claimed_at"),
        row.text("format"));
  }

  private static String textOrNull(Json value) {
    return value instanceof Json.Str s ? s.value() : null;
  }

  private static Integer intOrNull(Json value) {
    if (value instanceof Json.Num n) {
      return n.asLong().map(Long::intValue).orElse(null);
    }
    return null;
  }

  private static CardToken cardOf(Json value) {
    if (!(value instanceof Json.Obj o)) {
      return null;
    }
    String token = textOrNull(o.get("token"));
    String kind = textOrNull(o.get("kind"));
    return new CardToken(token == null ? "" : token)
        .lastFour(textOrNull(o.get("last_four")))
        .brand(textOrNull(o.get("brand")))
        .expiryMonth(intOrNull(o.get("expiry_month")))
        .expiryYear(intOrNull(o.get("expiry_year")))
        .providerCustomer(textOrNull(o.get("provider_customer")))
        .kind(kind == null ? "card" : kind);
  }

  private static Dispute disputeOf(Json value) {
    if (!(value instanceof Json.Obj o)) {
      return null;
    }
    String id = textOrNull(o.get("id"));
    String state = textOrNull(o.get("state"));
    return new Dispute(
        id == null ? "" : id, state == null ? "" : state, textOrNull(o.get("reason")));
  }

  private static Json field(Json.Obj o, String key) {
    Json v = o.get(key);
    return v == null ? Json.NULL : v;
  }

  /** A webhook event from its stored JSON. */
  public static WebhookEvent webhookEventFromJson(Json value) {
    if (!(value instanceof Json.Obj o)) {
      throw EgypayException.framework("stored webhook event: not an object");
    }
    try {
      String provider = textOrNull(field(o, "provider"));
      String rawStatus = textOrNull(field(o, "raw_status"));
      String key = textOrNull(field(o, "event_key"));
      String status = textOrNull(field(o, "status"));
      WebhookEvent e =
          new WebhookEvent(
              provider == null ? "" : provider,
              Status.parse(status == null ? "" : status),
              rawStatus == null ? "" : rawStatus,
              key == null ? "" : key);
      String kind = textOrNull(field(o, "kind"));
      e.kind(kind == null ? "payment" : kind);
      e.reference(textOrNull(field(o, "reference")));
      e.providerReference(textOrNull(field(o, "provider_reference")));
      e.transactionId(textOrNull(field(o, "transaction_id")));
      Json amount = field(o, "amount");
      e.amount(amount == Json.NULL ? null : Money.fromJson(amount));
      Json method = field(o, "method");
      e.method(method == Json.NULL ? null : Method.parse(method));
      Json signed = field(o, "signed_at");
      e.signedAt(signed == Json.NULL ? null : JsonText.toLong(signed));
      e.card(cardOf(field(o, "card")));
      e.completion(textOrNull(field(o, "completion")));
      e.payerCountry(textOrNull(field(o, "payer_country")));
      e.dispute(disputeOf(field(o, "dispute")));
      e.raw(field(o, "raw"));
      return e;
    } catch (EgypayException e) {
      if (e.code() == EgypayException.Code.FRAMEWORK) {
        throw e;
      }
      throw EgypayException.framework("stored webhook event: " + e.getMessage(), e);
    } catch (RuntimeException e) {
      throw EgypayException.framework("stored webhook event: " + e.getMessage(), e);
    }
  }

  /** The JSON form of a webhook event, as stored. */
  public static String webhookEventJson(WebhookEvent event) {
    return JsonCodec.encode(event);
  }

  /** Decode the receipt's stored event. */
  public static WebhookEvent receiptEvent(WebhookReceipt r) {
    Json value;
    try {
      value = JsonCodec.decode(r.event());
    } catch (RuntimeException e) {
      throw EgypayException.framework("stored webhook event: " + e.getMessage(), e);
    }
    return webhookEventFromJson(value);
  }

  /** An event key as stored (at most 191 characters). */
  public static String eventKey(String key) {
    int count = key.codePointCount(0, key.length());
    if (count <= 191) {
      return key;
    }
    return key.substring(0, key.offsetByCodePoints(0, 191));
  }

  /** Store a verified event; false when its event key was received before. */
  public static boolean insertReceipt(
      Ctx ctx, String tenantId, String provider, WebhookEvent event, String format) {
    Instant at = now(ctx);
    int inserted =
        db(ctx)
            .insertOrIgnore(
                RECEIPTS,
                values(
                    "tenant_id",
                    tenantId,
                    "provider",
                    provider,
                    "event_key",
                    eventKey(event.eventKey()),
                    "status",
                    "received",
                    "reference",
                    event.reference(),
                    "attempts",
                    0L,
                    "event",
                    webhookEventJson(event),
                    "format",
                    format,
                    "created_at",
                    at,
                    "updated_at",
                    at));
    return inserted > 0;
  }

  private static WebhookReceipt firstReceipt(Query q) {
    Row row = q.first();
    return row == null ? null : receiptOf(row);
  }

  /** The receipt of an event key. */
  public static WebhookReceipt findReceipt(Ctx ctx, String tenantId, String provider, String key) {
    return firstReceipt(
        db(ctx)
            .table(RECEIPTS)
            .where("tenant_id", tenantId)
            .where("provider", provider)
            .where("event_key", eventKey(key)));
  }

  /** The receipt with id. */
  public static WebhookReceipt findReceiptId(Ctx ctx, long id) {
    return firstReceipt(db(ctx).table(RECEIPTS).where("id", id));
  }

  /**
   * Receipts to process again: failed or never processed, or stuck in processing, last touched
   * before before, with fewer than maxAttempts attempts.
   */
  public static List<WebhookReceipt> retryableReceipts(
      Ctx ctx, String tenantId, Instant before, int limit, long maxAttempts) {
    List<WebhookReceipt> out = new ArrayList<>();
    for (Row row :
        db(ctx)
            .table(RECEIPTS)
            .where("tenant_id", tenantId)
            .where(
                q ->
                    q.whereIn("status", List.of("failed", "received"))
                        .orWhere(
                            q2 ->
                                q2.where("status", "processing").where("claimed_at", "<", before)))
            .where("updated_at", "<", before)
            .where("attempts", "<", maxAttempts)
            .orderBy("id")
            .limit(limit)
            .get()) {
      out.add(receiptOf(row));
    }
    return out;
  }

  /** Claim a receipt for processing; false when another worker holds it. */
  public static boolean claimReceipt(Ctx ctx, long id, long staleSeconds) {
    Instant at = now(ctx);
    Instant stale = at.minusSeconds(staleSeconds);
    int n =
        db(ctx)
            .table(RECEIPTS)
            .where("id", id)
            .where(
                q ->
                    q.whereIn("status", List.of("received", "failed"))
                        .orWhere(
                            q2 -> q2.where("status", "processing").where("claimed_at", "<", stale)))
            .update(values("status", "processing", "claimed_at", at, "updated_at", at));
    return n == 1;
  }

  /** Record how processing a receipt ended, and count the attempt. */
  public static void markReceipt(
      Ctx ctx, long id, String status, String reference, String lastError) {
    Database db = db(ctx);
    Instant at = now(ctx);
    Map<String, Object> v = values("status", status, "last_error", lastError, "updated_at", at);
    if (reference != null) {
      v.put("reference", reference);
    }
    if (status.equals("processed") || status.equals("ignored")) {
      v.put("processed_at", at);
    }
    db.table(RECEIPTS).where("id", id).update(v);
    db.table(RECEIPTS).where("id", id).increment("attempts", 1);
  }

  // ------------------------------------------------------------------------------------------
  // Outbox

  private static OutboxEntry outboxOf(Row row) {
    String payload = storedJsonText(row.get("payload"));
    return new OutboxEntry(
        row.longValue("id"),
        row.text("tenant_id", ""),
        row.longValue("payment_transaction_id"),
        row.text("kind", ""),
        row.text("dedupe_key", ""),
        payload == null ? "" : payload,
        row.text("status", ""),
        row.longValue("attempts"),
        row.text("last_error"),
        row.instant("claimed_at"),
        row.instant("delivered_at"),
        row.instant("created_at"),
        row.instant("updated_at"));
  }

  /** Queue an event; its id, or null when the dedupe key was queued before. */
  public static Long insertOutbox(
      Ctx ctx, String tenantId, long paymentId, String kind, String dedupeKey, Object payload) {
    Database db = db(ctx);
    Instant at = now(ctx);
    int inserted =
        db.insertOrIgnore(
            OUTBOX,
            values(
                "tenant_id", tenantId,
                "payment_transaction_id", paymentId,
                "kind", kind,
                "dedupe_key", dedupeKey,
                "payload", JsonCodec.encode(payload),
                "status", "pending",
                "attempts", 0L,
                "created_at", at,
                "updated_at", at));
    if (inserted == 0) {
      return null;
    }
    Row row =
        db.table(OUTBOX).where("tenant_id", tenantId).where("dedupe_key", dedupeKey).first("id");
    return row == null ? null : row.longValue("id");
  }

  private static OutboxEntry firstOutbox(Ctx ctx, long id) {
    Row row = db(ctx).table(OUTBOX).where("id", id).first();
    return row == null ? null : outboxOf(row);
  }

  /** Claim an entry for delivery; null when another worker holds it or it is done. */
  public static OutboxEntry claimOutbox(Ctx ctx, long id, long staleSeconds) {
    Instant at = now(ctx);
    Instant stale = at.minusSeconds(staleSeconds);
    int n =
        db(ctx)
            .table(OUTBOX)
            .where("id", id)
            .where(
                q ->
                    q.where("status", "pending")
                        .orWhere(
                            q2 -> q2.where("status", "delivering").where("claimed_at", "<", stale)))
            .update(values("status", "delivering", "claimed_at", at, "updated_at", at));
    if (n != 1) {
      return null;
    }
    return firstOutbox(ctx, id);
  }

  /** Record a delivery: delivered, or back to pending with the error (failed after maxAttempts). */
  public static void finishOutbox(Ctx ctx, long id, String deliveryError, long maxAttempts) {
    Instant at = now(ctx);
    OutboxEntry row = firstOutbox(ctx, id);
    long attempts = row == null ? 1 : row.attempts() + 1;
    Map<String, Object> v;
    if (deliveryError == null) {
      v = values("status", "delivered", "delivered_at", at, "last_error", null);
    } else {
      v =
          values(
              "status",
              attempts >= maxAttempts ? "failed" : "pending",
              "last_error",
              deliveryError);
    }
    v.put("attempts", attempts);
    v.put("updated_at", at);
    db(ctx).table(OUTBOX).where("id", id).update(v);
  }

  /** Undelivered entries last touched before before, oldest first. */
  public static List<OutboxEntry> pendingOutbox(
      Ctx ctx, String tenantId, Instant before, int limit) {
    Query q =
        db(ctx)
            .table(OUTBOX)
            .whereIn("status", List.of("pending", "delivering"))
            .where("updated_at", "<", before);
    if (tenantId != null) {
      q.where("tenant_id", tenantId);
    }
    List<OutboxEntry> out = new ArrayList<>();
    for (Row row : q.orderBy("id").limit(limit).get()) {
      out.add(outboxOf(row));
    }
    return out;
  }

  /** A payment's outbox entries, oldest first. */
  public static List<OutboxEntry> outboxFor(Ctx ctx, long paymentId) {
    List<OutboxEntry> out = new ArrayList<>();
    for (Row row :
        db(ctx).table(OUTBOX).where("payment_transaction_id", paymentId).orderBy("id").get()) {
      out.add(outboxOf(row));
    }
    return out;
  }

  // ------------------------------------------------------------------------------------------
  // Mirrors

  /** Owner tenantId's mirror of a centrally collected payment. */
  public static PaymentTransaction findMirror(Ctx ctx, String tenantId, String reference) {
    return first(
        db(ctx)
            .table(TRANSACTIONS)
            .where("tenant_id", tenantId)
            .where("reference", reference)
            .where("collector", "central"));
  }

  /** Store owner tenantId's mirror of a central payment (once). */
  public static void insertMirror(Ctx ctx, String tenantId, PaymentTransaction central) {
    Instant at = now(ctx);
    db(ctx)
        .insertOrIgnore(
            TRANSACTIONS,
            values(
                "tenant_id", tenantId,
                "provider", central.provider(),
                "driver", central.driver(),
                "reference", central.reference(),
                "provider_reference", central.providerReference(),
                "transaction_id", central.transactionId(),
                "amount_minor", central.amount().minor(),
                "refunded_minor", 0L,
                "currency", central.amount().currency(),
                "status", "pending",
                "method", central.method() == null ? null : jsonText(central.method()),
                "description", central.description(),
                "action", central.action() == null ? null : jsonText(central.action()),
                "customer", jsonText(central.customer()),
                "metadata", jsonText(central.metadata()),
                "collector", "central",
                "beneficiary_id", "",
                "mirror_of", central.reference(),
                "needs_review", false,
                "created_at", at,
                "updated_at", at));
  }
}
