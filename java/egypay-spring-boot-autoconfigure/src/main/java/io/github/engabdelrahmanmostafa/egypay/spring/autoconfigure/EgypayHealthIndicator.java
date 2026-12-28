package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.drivers.Drivers;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.migrations.Migrations;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/**
 * egypay's health ({@code /actuator/health/egypay}): its database answers and has every migration,
 * and the default gateway is configured. Details: the engine, pending migrations, the default
 * gateway and the gateways whose required configuration is present.
 */
public final class EgypayHealthIndicator implements HealthIndicator {
  private final Egypay egypay;

  public EgypayHealthIndicator(Egypay egypay) {
    this.egypay = egypay;
  }

  @Override
  public Health health() {
    Health.Builder health = Health.up();
    Database db = egypay.database();
    if (db != null) {
      try {
        db.select("SELECT 1");
        List<String> pending = Migrations.pendingMigrations(db, Migrations.allMigrations());
        health.withDetail("database", db.engine().wire());
        health.withDetail("pendingMigrations", pending);
        if (!pending.isEmpty()) {
          health.down();
        }
      } catch (RuntimeException e) {
        return Health.down().withDetail("database", "unreachable").withException(e).build();
      }
    }
    List<String> configured = new ArrayList<>();
    egypay
        .config()
        .drivers
        .forEach(
            (name, config) -> {
              if (configured(config)) {
                configured.add(name);
              }
            });
    String def = egypay.config().defaultGateway;
    health.withDetail("default", def);
    health.withDetail("configured", configured);
    if (!configured.contains(def)) {
      health.down().withDetail("reason", "the default gateway `" + def + "` is not configured");
    }
    return health.build();
  }

  private static boolean configured(DriverConfig config) {
    try {
      return Drivers.configKeys(config.driver()).missing(config).isEmpty();
    } catch (RuntimeException e) {
      return false;
    }
  }
}
