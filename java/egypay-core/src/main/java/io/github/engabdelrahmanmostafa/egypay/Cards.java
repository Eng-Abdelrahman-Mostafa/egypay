package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.gateway.CardToken;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Operation;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Saved cards: a checkout with the {@code save_card} option asks the gateway to keep the card; when
 * the payment settles with a verified card token (signed webhook or inquiry), egypay stores it
 * (payment_saved_cards, token encrypted with the application key, one row per token) for the
 * customer (the request's customer id). Later charges go through {@link Payments#chargeSavedCard},
 * on the gateway that saved the card, with the same checks and events as any payment.
 */
public final class Cards {
  private Cards() {}

  /** The table of the providers' customer ids kept for your customers. */
  public static final String PROVIDER_CUSTOMERS = "payment_provider_customers";

  /** The customer id a payment was made for ("" when none). */
  public static String customerIdOf(PaymentTransaction payment) {
    if (payment.customer() instanceof Json.Obj o && o.get("id") instanceof Json.Str s) {
      return s.value();
    }
    return "";
  }

  static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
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

  private static void rememberCard(
      Payments p, Ctx ctx, PaymentTransaction payment, CardToken card) {
    boolean asked =
        payment.metadata() != null
            && payment.metadata().get("egypay_save_card") instanceof Json.Bool b
            && b.value();
    String customer = customerIdOf(payment);
    if (!asked || customer.isEmpty() || card.token() == null || card.token().isEmpty()) {
      return;
    }
    String hash = sha256(card.token());
    Database db = Store.db(ctx);
    Row known =
        wrapped(
            () ->
                db.table(Store.SAVED_CARDS)
                    .where("tenant_id", payment.tenantId())
                    .where("provider", payment.provider())
                    .where("token_hash", hash)
                    .first("id"));
    if (known != null) {
      return;
    }
    String token;
    try {
      token = p.egypay().encrypter().encryptString(card.token());
    } catch (RuntimeException e) {
      throw EgypayException.config("cannot encrypt a card token: " + e.getMessage());
    }
    Instant at = Store.now(ctx);
    String kind = card.kind() == null || card.kind().isEmpty() ? "card" : card.kind();
    wrapped(
        () ->
            db.insertOrIgnore(
                Store.SAVED_CARDS,
                Store.values(
                    "tenant_id",
                    payment.tenantId(),
                    "provider",
                    payment.provider(),
                    "customer",
                    customer,
                    "reference",
                    payment.reference(),
                    "status",
                    "active",
                    "token",
                    token,
                    "token_hash",
                    hash,
                    "last_four",
                    card.lastFour(),
                    "brand",
                    card.brand(),
                    "expiry_month",
                    card.expiryMonth() == null ? null : (long) card.expiryMonth(),
                    "expiry_year",
                    card.expiryYear() == null ? null : (long) card.expiryYear(),
                    "is_default",
                    false,
                    "provider_customer",
                    card.providerCustomer(),
                    "kind",
                    kind,
                    "created_at",
                    at,
                    "updated_at",
                    at)));
    if (card.providerCustomer() != null) {
      rememberProviderCustomer(ctx, payment, card.providerCustomer());
    }
  }

  private static void rememberProviderCustomer(
      Ctx ctx, PaymentTransaction payment, String providerCustomer) {
    String customer = customerIdOf(payment);
    if (customer.isEmpty()) {
      return;
    }
    Instant at = Store.now(ctx);
    wrapped(
        () ->
            Store.db(ctx)
                .insertOrIgnore(
                    PROVIDER_CUSTOMERS,
                    Store.values(
                        "tenant_id", payment.tenantId(),
                        "provider", payment.provider(),
                        "customer", customer,
                        "provider_customer_id", providerCustomer,
                        "created_at", at,
                        "updated_at", at)));
  }

  /** The provider's customer id kept for customer ("" when none). */
  public static String knownProviderCustomer(
      Ctx ctx, String tenantId, String provider, String customer) {
    Row row =
        wrapped(
            () ->
                Store.db(ctx)
                    .table(PROVIDER_CUSTOMERS)
                    .where("tenant_id", tenantId)
                    .where("provider", provider)
                    .where("customer", customer)
                    .first("provider_customer_id"));
    return row == null ? "" : row.text("provider_customer_id", "");
  }

  /**
   * Give a provider that keeps customers (Stripe) the one it made for the request's customer,
   * unless the request names one.
   */
  static void withProviderCustomer(
      Ctx ctx, String tenantId, String provider, CheckoutRequest request) {
    String id = request.customer() == null ? null : request.customer().id();
    if (id == null || id.isEmpty()) {
      return;
    }
    if (request.options() != null && request.options().has("provider_customer")) {
      return;
    }
    String known = knownProviderCustomer(ctx, tenantId, provider, id);
    if (known.isEmpty()) {
      return;
    }
    request.option("provider_customer", known);
  }

  private static boolean savedBy(Ctx ctx, PaymentTransaction payment) {
    Row row =
        wrapped(
            () ->
                Store.db(ctx)
                    .table(Store.SAVED_CARDS)
                    .where("tenant_id", payment.tenantId())
                    .where("provider", payment.provider())
                    .where("reference", payment.reference())
                    .first("id"));
    return row != null;
  }

  /**
   * Store the card an update reports for a paid payment (on the transition, or by a later inquiry
   * that looked it up): kept once per token. It runs in the settlement transaction.
   */
  static void keepCard(Payments p, Ctx ctx, Update u, Payments.Applied result) {
    if (u.card == null
        || result.mismatch()
        || result.payment() == null
        || u.status != Status.PAID
        || result.payment().status() != Status.PAID) {
      return;
    }
    rememberCard(p, ctx, result.payment(), u.card);
  }

  /**
   * The best-effort card lookup after a signed paid webhook that carried no card, for a payment
   * that asked to save one: the driver's inquiry is where it finds the card.
   */
  static void lookUpCard(
      Payments p,
      Ctx ctx,
      String owner,
      WebhookEvent event,
      Driver driver,
      Payments.Applied result) {
    PaymentTransaction payment = result.payment();
    if (!"payment".equals(event.kind())
        || event.card() != null
        || event.status() != Status.PAID
        || result.mismatch()
        || payment == null
        || payment.status() != Status.PAID
        || payment.paymentRef().saveCardFor() == null
        || !driver.capabilities().supports(Operation.INQUIRE)) {
      return;
    }
    try {
      if (savedBy(p.in(ctx, owner), payment)) {
        return;
      }
    } catch (RuntimeException e) {
      return;
    }
    try {
      p.syncPayment(ctx, payment);
    } catch (RuntimeException e) {
      p.egypay()
          .log()
          .warn(
              "egypay saved card lookup failed",
              Map.of("reference", payment.reference(), "error", String.valueOf(e.getMessage())));
    }
  }

  static List<SavedCard> savedCards(Payments p, String customer, Ctx ctx) {
    String owner = p.owner(ctx);
    Ctx sctx = p.in(ctx, owner);
    List<Row> rows =
        wrapped(
            () ->
                Store.db(sctx)
                    .table(Store.SAVED_CARDS)
                    .where("tenant_id", owner)
                    .where("customer", customer)
                    .where("status", "active")
                    .orderByDesc("id")
                    .get());
    List<SavedCard> out = new ArrayList<>();
    for (Row row : rows) {
      out.add(SavedCard.of(row));
    }
    return out;
  }

  private static SavedCard savedCard(Payments p, Ctx ctx, String owner, long id) {
    Ctx sctx = p.in(ctx, owner);
    Row row =
        wrapped(
            () ->
                Store.db(sctx)
                    .table(Store.SAVED_CARDS)
                    .where("tenant_id", owner)
                    .where("id", id)
                    .where("status", "active")
                    .first());
    if (row == null) {
      throw EgypayException.notFound("saved card #" + id);
    }
    return SavedCard.of(row);
  }

  static void deleteSavedCard(Payments p, long id, Ctx ctx) {
    String owner = p.owner(ctx);
    SavedCard card = savedCard(p, ctx, owner, id);
    Ctx sctx = p.in(ctx, owner);
    Map<String, Object> values = new java.util.HashMap<>();
    values.put("status", "deleted");
    values.put("token", null);
    values.put("updated_at", Store.now(sctx));
    wrapped(() -> Store.db(sctx).table(Store.SAVED_CARDS).where("id", card.id()).update(values));
  }

  static StartedPayment chargeSavedCard(Payments p, long cardId, CheckoutRequest request, Ctx ctx) {
    String owner = p.owner(ctx);
    SavedCard card = savedCard(p, ctx, owner, cardId);
    String customer = request.customer() == null ? null : request.customer().id();
    if (customer == null || !customer.equals(card.customer())) {
      throw EgypayException.invalidRequest("the card belongs to another customer");
    }
    String token;
    try {
      token = p.egypay().encrypter().decryptString(card.token() == null ? "" : card.token());
    } catch (RuntimeException e) {
      throw EgypayException.config("cannot decrypt a card token: " + e.getMessage());
    }
    CardToken instrument =
        new CardToken(token)
            .kind(card.kind())
            .providerCustomer(card.providerCustomer())
            .lastFour(card.lastFour())
            .brand(card.brand());
    return p.start(ctx, owner, card.provider(), request, instrument);
  }
}
