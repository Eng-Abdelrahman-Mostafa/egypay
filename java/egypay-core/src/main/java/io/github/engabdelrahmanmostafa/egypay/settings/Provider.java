package io.github.engabdelrahmanmostafa.egypay.settings;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import java.util.Map;

/** A source of per-owner setting values (normally the settings table). */
@FunctionalInterface
public interface Provider {
  /**
   * The values of group stored for owner ("" central, a tenant id), by property name; properties it
   * has nothing for are left out. A failed read is an error, never replaced by a default.
   */
  Map<String, Value> load(Ctx ctx, String owner, String group);
}
