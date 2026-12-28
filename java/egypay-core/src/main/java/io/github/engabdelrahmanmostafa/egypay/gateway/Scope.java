package io.github.engabdelrahmanmostafa.egypay.gateway;

import java.util.Objects;

/** Which owner's payments an API call acts on: the current one, central, or a tenant. */
public final class Scope {
  /** The owner key stored in {@code tenant_id} for central rows. */
  public static final String CENTRAL_OWNER = "";

  /** The kinds of scope. */
  public enum Kind {
    CURRENT,
    CENTRAL,
    TENANT
  }

  public static final Scope CURRENT = new Scope(Kind.CURRENT, "");
  public static final Scope CENTRAL = new Scope(Kind.CENTRAL, "");

  private final Kind kind;
  private final String tenant;

  private Scope(Kind kind, String tenant) {
    this.kind = kind;
    this.tenant = tenant;
  }

  /** A tenant's scope. */
  public static Scope tenant(String id) {
    return new Scope(Kind.TENANT, id);
  }

  /**
   * Parse {@code central}, {@code current} (or empty) or {@code tenant:<id>}; config error
   * otherwise.
   */
  public static Scope parse(String value) {
    String v = value.trim();
    if (v.equals("central")) {
      return CENTRAL;
    }
    if (v.equals("current") || v.isEmpty()) {
      return CURRENT;
    }
    if (v.startsWith("tenant:") && !v.substring(7).trim().isEmpty()) {
      return tenant(v.substring(7).trim());
    }
    throw EgypayException.config("unknown scope `" + v + "` (central, current or tenant:<id>)");
  }

  public Kind kind() {
    return kind;
  }

  public boolean isCurrent() {
    return kind == Kind.CURRENT;
  }

  public boolean isCentral() {
    return kind == Kind.CENTRAL;
  }

  public boolean isTenant() {
    return kind == Kind.TENANT;
  }

  /** The tenant id, when this is a tenant scope; else null. */
  public String tenantId() {
    return kind == Kind.TENANT ? tenant : null;
  }

  @Override
  public String toString() {
    return kind == Kind.TENANT
        ? "tenant:" + tenant
        : kind.name().toLowerCase(java.util.Locale.ROOT);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Scope s && s.kind == kind && s.tenant.equals(tenant);
  }

  @Override
  public int hashCode() {
    return Objects.hash(kind, tenant);
  }
}
