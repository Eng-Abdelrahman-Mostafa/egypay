package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** An in-memory {@link TenantResolver}: tenant id to its egypay data. */
public final class StaticTenants implements TenantResolver {
  private final Map<String, Json.Obj> data = new LinkedHashMap<>();

  public StaticTenants() {}

  public StaticTenants(Map<String, Json.Obj> data) {
    data.forEach(this::put);
  }

  /** Add (or replace) a tenant (null data: a tenant without egypay data). */
  public synchronized StaticTenants put(String id, Json.Obj tenantData) {
    data.put(id, tenantData == null ? Json.obj() : tenantData);
    return this;
  }

  @Override
  public synchronized Json.Obj tenant(Ctx ctx, String id) {
    return data.get(id);
  }

  @Override
  public synchronized List<String> tenants(Ctx ctx) {
    return new ArrayList<>(data.keySet());
  }
}
