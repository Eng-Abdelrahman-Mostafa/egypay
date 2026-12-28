package io.github.engabdelrahmanmostafa.egypay.circuit;

/**
 * The consecutive outages of one (owner, gateway) and, while open, when the circuit half-opens
 * (epoch milliseconds; null while closed).
 */
public record CircuitState(long failures, Long openUntil) {}
