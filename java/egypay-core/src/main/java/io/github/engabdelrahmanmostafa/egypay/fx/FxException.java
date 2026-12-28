package io.github.engabdelrahmanmostafa.egypay.fx;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;

/**
 * Why a conversion or a refund share could not be computed. The codes are shared with the other
 * ports: amount_too_small, rounding_necessary, invalid_rate, currency_mismatch,
 * refund_exceeds_paid, rate_not_found, overflow.
 */
public final class FxException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public static final String AMOUNT_TOO_SMALL = "amount_too_small";
  public static final String ROUNDING_NECESSARY = "rounding_necessary";
  public static final String INVALID_RATE = "invalid_rate";
  public static final String CURRENCY_MISMATCH = "currency_mismatch";
  public static final String REFUND_EXCEEDS_PAID = "refund_exceeds_paid";
  public static final String RATE_NOT_FOUND = "rate_not_found";
  public static final String OVERFLOW = "overflow";

  private final String code;

  public FxException(String code) {
    super(code);
    this.code = code;
  }

  public String code() {
    return code;
  }

  /** The error as egypay's fx error (code fx with this FX code). */
  public EgypayException gateway() {
    return EgypayException.fx(code);
  }
}
