package io.github.engabdelrahmanmostafa.egypay.testing;

import io.github.engabdelrahmanmostafa.egypay.Commands;
import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.Routes;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.store.OutboxEntry;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.store.WebhookReceipt;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An egypay manager on a migrated database, with the fake driver as the default gateway, an event
 * recorder and a test clock. Close it when done (it drops a fresh database).
 */
public final class Harness implements AutoCloseable {
  /** The engine of the harness's database (null when not made by {@link EgypayTest#fresh}). */
  public Engine engine;

  /** The database. */
  public final Database db;

  /** The manager. */
  public Egypay egypay;

  /** The recorded events. */
  public final Recorder events;

  /** The clock the context reads. */
  public final TestClock clock;

  /** The context calls run with (the clock's time). */
  public Ctx context;

  /** The fake gateway of the "fake" driver. */
  public FakeGateway fake;

  private final List<Runnable> cleanup = new ArrayList<>();

  public Harness(Database db, Egypay egypay, Recorder events, TestClock clock, Ctx context) {
    this.db = db;
    this.egypay = egypay;
    this.events = events;
    this.clock = clock;
    this.context = context;
    this.fake = egypay.fake("fake");
  }

  /** The payment service. */
  public Payments payments() {
    return egypay.payments();
  }

  /**
   * Send request (its method, headers, query and body) to egypay's routes at path with the
   * harness's context.
   */
  public Routes.Response send(String method, String path, IncomingRequest request) {
    Map<String, String> headers = new LinkedHashMap<>();
    byte[] body = null;
    if (request != null) {
      headers.putAll(request.headers());
      body = request.body();
    }
    return egypay.serve(Routes.Request.of(method, path, headers, body), context);
  }

  /** Post a webhook to path. */
  public Routes.Response post(String path, IncomingRequest request) {
    return send("POST", path, request);
  }

  /** Request path. */
  public Routes.Response get(String path) {
    return send("GET", path, null);
  }

  /** Start a payment of minor EGP piastres on the default gateway. */
  public StartedPayment checkout(long minor) {
    return payments().checkout("", CheckoutRequest.of(Money.egp(minor)), context);
  }

  /** The harness's context bound to its database. */
  public Ctx dbContext() {
    return context.withDatabase(db);
  }

  /** How many rows table holds. */
  public long count(String table) {
    return db.table(table).count();
  }

  /** Every stored webhook receipt, oldest first. */
  public List<WebhookReceipt> receipts() {
    List<WebhookReceipt> out = new ArrayList<>();
    for (Row row : db.table(Store.RECEIPTS).orderBy("id").get()) {
      WebhookReceipt receipt = Store.findReceiptId(dbContext(), row.longValue("id"));
      if (receipt != null) {
        out.add(receipt);
      }
    }
    return out;
  }

  /** Every outbox row, oldest first. */
  public List<OutboxEntry> outboxRows() {
    List<OutboxEntry> out = new ArrayList<>();
    for (Row row : db.table(Store.TRANSACTIONS).orderBy("id").get()) {
      out.addAll(Store.outboxFor(dbContext(), row.longValue("id")));
    }
    out.sort(Comparator.comparingLong(OutboxEntry::id));
    return out;
  }

  /** Run one of egypay's console commands with the harness's context (its clock and database). */
  public Commands.Result command(String line) {
    return egypay.commands().run(line, dbContext());
  }

  /** Run fn when the harness is closed. */
  public void onClose(Runnable fn) {
    cleanup.add(fn);
  }

  /** Release the database. */
  @Override
  public void close() {
    List<Runnable> fns = new ArrayList<>(cleanup);
    cleanup.clear();
    Collections.reverse(fns);
    for (Runnable fn : fns) {
      fn.run();
    }
  }

  @Override
  public String toString() {
    return "Harness{" + engine + "}";
  }
}
