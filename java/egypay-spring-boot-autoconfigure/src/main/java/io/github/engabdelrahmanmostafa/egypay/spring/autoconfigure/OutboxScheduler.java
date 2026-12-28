package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.Outbox;
import io.github.engabdelrahmanmostafa.egypay.Tenancy;
import io.github.engabdelrahmanmostafa.egypay.TenantResolver;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.context.SmartLifecycle;

/**
 * Delivers the payment events whose first delivery failed, on a fixed delay, for the central
 * application and (with tenancy) every tenant: the scheduled form of {@code egypay:outbox}. It runs
 * on its own daemon thread, so the application needs no {@code @EnableScheduling}.
 */
public final class OutboxScheduler implements SmartLifecycle {
  private final Egypay egypay;
  private final Duration interval;
  private final Duration olderThan;
  private final int limit;
  private final AtomicLong delivered = new AtomicLong();
  private ScheduledExecutorService executor;

  public OutboxScheduler(Egypay egypay, Duration interval, Duration olderThan, int limit) {
    this.egypay = egypay;
    this.interval = interval;
    this.olderThan = olderThan;
    this.limit = limit;
  }

  /** Deliver once now; how many rows were delivered. */
  public long deliver() {
    long done = 0;
    List<String> owners = new ArrayList<>();
    owners.add(Tenancy.CENTRAL_OWNER);
    TenantResolver tenants = egypay.tenancy();
    if (tenants != null) {
      try {
        owners.addAll(tenants.tenants(Ctx.BACKGROUND));
      } catch (RuntimeException e) {
        egypay.log().error("egypay could not list the tenants", Map.of("error", String.valueOf(e)));
      }
    }
    for (String owner : owners) {
      Scope scope = owner.isEmpty() ? Scope.CENTRAL : Scope.tenant(owner);
      try {
        Outbox.Delivery d =
            egypay
                .payments()
                .scope(scope)
                .deliverOutbox(
                    olderThan.toMillis(), limit, Tenancy.withTenant(Ctx.BACKGROUND, owner));
        done += d.delivered();
      } catch (RuntimeException e) {
        egypay
            .log()
            .error(
                "egypay could not deliver the outbox",
                Map.of("owner", owner, "error", String.valueOf(e.getMessage())));
      }
    }
    delivered.addAndGet(done);
    return done;
  }

  /** How many rows the schedule delivered so far. */
  public long delivered() {
    return delivered.get();
  }

  @Override
  public synchronized void start() {
    if (executor != null) {
      return;
    }
    executor =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "egypay-outbox");
              t.setDaemon(true);
              return t;
            });
    long every = Math.max(1, interval.toMillis());
    executor.scheduleWithFixedDelay(this::deliver, every, every, TimeUnit.MILLISECONDS);
  }

  @Override
  public synchronized void stop() {
    if (executor != null) {
      executor.shutdownNow();
      executor = null;
    }
  }

  @Override
  public synchronized boolean isRunning() {
    return executor != null;
  }
}
