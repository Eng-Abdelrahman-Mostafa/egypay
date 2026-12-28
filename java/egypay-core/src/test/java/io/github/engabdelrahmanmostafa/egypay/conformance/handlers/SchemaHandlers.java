package io.github.engabdelrahmanmostafa.egypay.conformance.handlers;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.conformance.Vectors;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.migrations.SchemaSnapshot;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases;

/**
 * db.schema: migrate a fresh database and read its catalogue. Engines not configured are skipped.
 */
public final class SchemaHandlers {
  private SchemaHandlers() {}

  public static void register() {
    Registry.register(
        "db.schema",
        c -> {
          Engine engine = Engine.of(str(c.input(), "engine"));
          if (!TestDatabases.configured(engine)) {
            throw new Vectors.NotPorted(engine + " is not configured in this run");
          }
          return SchemaSnapshot.snapshot(engine);
        });
  }
}
