package io.github.engabdelrahmanmostafa.egypay.migrations;

import java.util.function.Consumer;

/**
 * Options of {@link Migrations#migrate(io.github.engabdelrahmanmostafa.egypay.db.Database,
 * java.util.List, MigrateOptions)}.
 */
public final class MigrateOptions {
  private String tenant;
  private Consumer<String> starting;

  public static MigrateOptions defaults() {
    return new MigrateOptions();
  }

  /**
   * The tenant whose own database this is (database-per-tenant): rows written before tenant ids
   * existed become the tenant's.
   */
  public String tenant() {
    return tenant;
  }

  public MigrateOptions tenant(String v) {
    tenant = v;
    return this;
  }

  /** Called with each migration's name just before it runs. */
  public Consumer<String> starting() {
    return starting;
  }

  public MigrateOptions starting(Consumer<String> v) {
    starting = v;
    return this;
  }
}
