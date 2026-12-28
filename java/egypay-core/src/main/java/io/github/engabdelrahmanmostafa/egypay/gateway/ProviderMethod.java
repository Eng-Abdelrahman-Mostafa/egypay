package io.github.engabdelrahmanmostafa.egypay.gateway;

/** A method the provider lists for an amount, with its customer charge. */
public record ProviderMethod(
    Method method, String code, String label, Money serviceCharge, Money total, String imageUrl) {}
