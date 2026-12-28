package io.github.engabdelrahmanmostafa.egypay.circuit;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Circuit state in this process. */
public final class MemoryCircuitStore implements CircuitStore {
  private final Map<List<String>, CircuitState> states = new ConcurrentHashMap<>();

  @Override
  public CircuitState get(String owner, String gateway) {
    return states.get(List.of(owner, gateway));
  }

  @Override
  public void put(String owner, String gateway, CircuitState state) {
    states.put(List.of(owner, gateway), state);
  }

  @Override
  public void forget(String owner, String gateway) {
    states.remove(List.of(owner, gateway));
  }

  @Override
  public void clear() {
    states.clear();
  }
}
