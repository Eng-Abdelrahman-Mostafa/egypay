package io.github.engabdelrahmanmostafa.egypay.migrations;

import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;

/**
 * What a migration runs with: the database engine, and the tenant whose own database this is
 * (database-per-tenant), or null.
 */
public record MigrationContext(Engine engine, String tenant) {}
