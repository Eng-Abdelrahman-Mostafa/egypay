package io.github.engabdelrahmanmostafa.egypay.settings;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Setting values held in memory (tests, or values built in code). */
public final class MemoryProvider implements Provider {
  private final Map<List<String>, Map<String, Value>> rows = new ConcurrentHashMap<>();

  /** Store property name of group for owner. */
  public MemoryProvider set(String owner, String group, String name, Value value) {
    rows.computeIfAbsent(List.of(owner, group), k -> new LinkedHashMap<>()).put(name, value);
    return this;
  }

  /** A copy of the values stored for owner and group. */
  @Override
  public Map<String, Value> load(Ctx ctx, String owner, String group) {
    Map<String, Value> values = rows.get(List.of(owner, group));
    return values == null ? new LinkedHashMap<>() : new LinkedHashMap<>(values);
  }
}
