package io.github.engabdelrahmanmostafa.egypay.circuit;

/** Where a breaker keeps its state, per owner ("" central, a tenant id) and gateway. */
public interface CircuitStore {
  CircuitState get(String owner, String gateway);

  void put(String owner, String gateway, CircuitState state);

  void forget(String owner, String gateway);

  void clear();
}
