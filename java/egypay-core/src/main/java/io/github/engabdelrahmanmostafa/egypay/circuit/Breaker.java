package io.github.engabdelrahmanmostafa.egypay.circuit;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * The per-(owner, gateway) circuit breaker: threshold consecutive outages open the circuit for the
 * cooldown; while open the gateway is skipped. After the cooldown one request is let through
 * (half open); a success closes the circuit, a failure opens it again. A refusal resets the count.
 * A zero threshold disables it.
 */
public final class Breaker {
  private static final Logger LOG = Logger.getLogger(Breaker.class.getName());
  private static final long U32_MAX = 0xFFFF_FFFFL;

  private final long threshold;
  private final long cooldownMs;
  private final CircuitStore store;
  private final Map<List<String>, Object> locks = new ConcurrentHashMap<>();

  public Breaker(long threshold, long cooldownMs) {
    this(threshold, cooldownMs, new MemoryCircuitStore());
  }

  public Breaker(long threshold, long cooldownMs, CircuitStore store) {
    this.threshold = threshold;
    this.cooldownMs = cooldownMs;
    this.store = store;
  }

  public long threshold() {
    return threshold;
  }

  public long cooldownMs() {
    return cooldownMs;
  }

  private Object lock(String owner, String gateway) {
    return locks.computeIfAbsent(List.of(owner, gateway), k -> new Object());
  }

  /** Whether gateway of owner may be called now (the first call after the cooldown half-opens). */
  public boolean isClosed(Ctx ctx, String owner, String gateway) {
    if (threshold == 0) {
      return true;
    }
    synchronized (lock(owner, gateway)) {
      CircuitState s = store.get(owner, gateway);
      if (s == null || s.openUntil() == null) {
        return true;
      }
      if (ctx.now().toEpochMilli() < s.openUntil()) {
        return false;
      }
      store.put(owner, gateway, new CircuitState(threshold - 1, null));
      return true;
    }
  }

  /** Record the outcome of a call: null is a success. */
  public void record(Ctx ctx, String owner, String gateway, Throwable outcome) {
    if (threshold == 0) {
      return;
    }
    synchronized (lock(owner, gateway)) {
      if (outcome == null || !EgypayException.of(outcome).isOutage()) {
        store.forget(owner, gateway);
        return;
      }
      CircuitState s = store.get(owner, gateway);
      if (s == null) {
        s = new CircuitState(0, null);
      }
      long failures = s.failures() < U32_MAX ? s.failures() + 1 : s.failures();
      Long openUntil = s.openUntil();
      if (failures >= threshold) {
        openUntil = ctx.now().toEpochMilli() + cooldownMs;
        LOG.warning(
            "egypay opened the gateway's circuit (gateway "
                + gateway
                + ", owner "
                + (owner.isEmpty() ? "central" : owner)
                + ")");
      }
      store.put(owner, gateway, new CircuitState(failures, openUntil));
    }
  }

  /** Close every circuit. */
  public void reset() {
    store.clear();
  }
}
