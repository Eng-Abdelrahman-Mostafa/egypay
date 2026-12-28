package io.github.engabdelrahmanmostafa.egypay.store;

import java.time.Instant;

/** An exchange rate locked for an intent (a payment_fx_quotes row); id is 0 before it is stored. */
public record Quote(
    long id,
    String tenantId,
    String reference,
    long intentId,
    long generation,
    long baseMinor,
    String baseCurrency,
    String presentmentCurrency,
    String rate,
    String per,
    String rateDate,
    String rateProvider,
    String rounding,
    long markupBps,
    Instant expiresAt) {}
