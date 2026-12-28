package io.github.engabdelrahmanmostafa.egypay.gateway;

/** A dispute, chargeback or reversal. */
public record Dispute(String id, String state, String reason) {}
