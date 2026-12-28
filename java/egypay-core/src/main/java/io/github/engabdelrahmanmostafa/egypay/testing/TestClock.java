package io.github.engabdelrahmanmostafa.egypay.testing;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import java.time.Duration;
import java.time.Instant;

/** A test clock: it stands still until moved. Thread-safe. */
public final class TestClock {
  private volatile Instant now;

  public TestClock(Instant start) {
    this.now = start;
  }

  /** The clock's time. */
  public Instant now() {
    return now;
  }

  /** Move the clock on by d. */
  public synchronized void advance(Duration d) {
    now = now.plus(d);
  }

  /** Move the clock to at. */
  public void set(Instant at) {
    now = at;
  }

  /** ctx reading time from the clock. */
  public Ctx context(Ctx ctx) {
    return ctx.withClock(this::now);
  }

  /** The background context reading time from the clock. */
  public Ctx context() {
    return context(Ctx.BACKGROUND);
  }
}
