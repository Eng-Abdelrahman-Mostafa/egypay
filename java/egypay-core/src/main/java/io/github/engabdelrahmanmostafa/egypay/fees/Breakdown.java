package io.github.engabdelrahmanmostafa.egypay.fees;

import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import java.util.List;

/**
 * The fees on one transaction: what the customer paid, what the gateway keeps, the platform's
 * commission, what is left (never below zero) and the names of the rules that applied.
 */
public record Breakdown(
    Money gross, Money gatewayCost, Money commission, Money net, List<String> rules) {}
