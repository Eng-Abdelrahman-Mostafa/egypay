package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** An in-memory payout driver for tests (the only built-in payout driver). */
public final class FakePayouts implements PayoutGateway {
  /** A payout the fake sent. */
  public record Sent(String reference, PayoutGateway.Request request) {}

  private final List<Sent> sent = new ArrayList<>();
  private final Map<String, PayoutGateway.Status> statuses = new HashMap<>();
  private RuntimeException failNext;

  /** Make the next call fail with error. */
  public synchronized void failNext(RuntimeException error) {
    failNext = error;
  }

  /** Make status checks (and sends) of reference report status. */
  public synchronized void setStatus(String reference, PayoutGateway.Status status) {
    statuses.put(reference, status);
  }

  /** The payouts sent. */
  public synchronized List<Sent> sent() {
    return List.copyOf(sent);
  }

  @Override
  public String name() {
    return "fake";
  }

  private void take() {
    RuntimeException error = failNext;
    failNext = null;
    if (error != null) {
      throw error;
    }
  }

  private PayoutGateway.Status statusOf(String reference) {
    return statuses.getOrDefault(reference, PayoutGateway.Status.PENDING);
  }

  @Override
  public synchronized Result send(
      Ctx ctx, DriverConfig config, String reference, PayoutGateway.Request request) {
    take();
    sent.add(new Sent(reference, request));
    PayoutGateway.Status status = statusOf(reference);
    return new Result(status, "fake_payout_" + reference, Json.obj("status", status.wire()));
  }

  @Override
  public synchronized Result status(
      Ctx ctx, DriverConfig config, String reference, String providerReference) {
    take();
    return new Result(statusOf(reference), null, Json.NULL);
  }
}
