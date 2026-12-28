package io.github.engabdelrahmanmostafa.egypay.migrations;

import io.github.engabdelrahmanmostafa.egypay.db.Database;

/** A named schema change, run once and recorded in the {@code migrations} table. */
public interface Migration {
  /** The unique name; names sort in the order the migrations run. */
  String name();

  /** Apply the change on db (its queries join the migration's transaction). */
  void run(Database db, MigrationContext ctx);

  /** A migration from a name and a body. */
  static Migration of(String name, Body body) {
    return new Migration() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public void run(Database db, MigrationContext ctx) {
        body.run(db, ctx);
      }

      @Override
      public String toString() {
        return name;
      }
    };
  }

  /** A migration's body. */
  @FunctionalInterface
  interface Body {
    void run(Database db, MigrationContext ctx);
  }
}
