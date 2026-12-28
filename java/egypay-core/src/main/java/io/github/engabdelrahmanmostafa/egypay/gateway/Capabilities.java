package io.github.engabdelrahmanmostafa.egypay.gateway;

import java.util.List;

/**
 * What a driver can do: operations with a provider API, the method kinds the provider offers,
 * whether the webhook signature covers status and amount (when false an inquiry decides), whether
 * webhooks carry a signed timestamp checked against the tolerance, partial refunds, and its
 * currency facts.
 */
public record Capabilities(
    List<Operation> operations,
    List<String> methods,
    boolean signatureCoversOutcome,
    boolean signedTimestamp,
    boolean partialRefunds,
    CurrencyFacts currencies) {

  public boolean supports(Operation op) {
    return operations.contains(op);
  }
}
