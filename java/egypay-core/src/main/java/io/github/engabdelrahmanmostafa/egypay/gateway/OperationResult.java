package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;

/** What the provider said about a refund, void or capture ({@code raw} redacted). */
public record OperationResult(OperationStatus status, String providerId, Money amount, Json raw) {}
