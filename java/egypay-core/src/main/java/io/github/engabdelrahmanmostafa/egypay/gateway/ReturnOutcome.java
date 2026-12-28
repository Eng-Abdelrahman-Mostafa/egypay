package io.github.engabdelrahmanmostafa.egypay.gateway;

/**
 * A browser return after verification where the provider signs it. {@code verified}: the provider
 * signed the return and the signature was valid.
 */
public record ReturnOutcome(String reference, String providerReference, boolean verified) {}
