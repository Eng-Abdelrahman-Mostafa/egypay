package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;

/** The tenant a call runs as, carried by its {@link Ctx}, and the owner a scope stands for. */
public final class Tenancy {
  private Tenancy() {}

  /** The ctx value key of the tenant a call runs as. */
  public static final String TENANT_KEY = "egypay.tenant";

  /** The central application's owner id. */
  public static final String CENTRAL_OWNER = Scope.CENTRAL_OWNER;

  /** ctx running as tenant id ("" or null leaves every tenant: central). */
  public static Ctx withTenant(Ctx ctx, String id) {
    return ctx.withValue(TENANT_KEY, id == null || id.isEmpty() ? null : id);
  }

  /** The tenant ctx runs as (null outside a tenant). */
  public static String currentTenant(Ctx ctx) {
    return ctx.value(TENANT_KEY) instanceof String s && !s.isEmpty() ? s : null;
  }

  /** The owner ctx runs as ("" for the central application). */
  public static String currentOwner(Ctx ctx) {
    String t = currentTenant(ctx);
    return t == null ? CENTRAL_OWNER : t;
  }

  /** The owner a scope stands for in ctx. */
  public static String ownerOf(Ctx ctx, Scope scope) {
    if (scope.isCentral()) {
      return CENTRAL_OWNER;
    }
    if (!scope.isCurrent()) {
      return scope.tenantId() == null ? CENTRAL_OWNER : scope.tenantId();
    }
    return currentOwner(ctx);
  }

  /** The scope of an owner id. */
  public static Scope scopeOfOwner(String owner) {
    return owner.equals(CENTRAL_OWNER) ? Scope.CENTRAL : Scope.tenant(owner);
  }
}
