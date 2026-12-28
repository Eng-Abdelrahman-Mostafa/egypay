package io.github.engabdelrahmanmostafa.egypay.fees;

import io.github.engabdelrahmanmostafa.egypay.gateway.Money;

/** The totals for one currency. */
public record Totals(long count, Money gross, Money gatewayCost, Money commission, Money net) {}
