package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.util.List;

/**
 * What egypay needs from a tenancy implementation: each tenant's egypay data ({@code {"default": …,
 * "drivers": {name: {…}}}} and its settings) and every tenant's id. egypay depends on no tenancy
 * library.
 */
public interface TenantResolver {
  /**
   * Tenant id's egypay data: null when there is no such tenant (an empty object when the tenant has
   * no egypay data).
   */
  Json.Obj tenant(Ctx ctx, String id);

  /** Every tenant's id (for commands that run per tenant). */
  List<String> tenants(Ctx ctx);
}
