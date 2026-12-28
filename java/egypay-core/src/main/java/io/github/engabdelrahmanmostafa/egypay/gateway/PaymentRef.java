package io.github.engabdelrahmanmostafa.egypay.gateway;

/**
 * An existing payment, for inquiries, refunds and voids. {@code saveCardFor} is the customer the
 * card should be saved for, when the payment asked.
 */
public record PaymentRef(
    String reference,
    String providerReference,
    String transactionId,
    Money amount,
    String saveCardFor) {

  /** The provider's payment id, or invalid_request. */
  public String requireProviderReference(String driver) {
    if (providerReference == null) {
      throw EgypayException.invalidRequest(
          "`" + driver + "` needs the provider's payment id for `" + reference + "`");
    }
    return providerReference;
  }

  /** The provider's transaction id, or invalid_request. */
  public String requireTransactionId(String driver) {
    if (transactionId == null) {
      throw EgypayException.invalidRequest(
          "`"
              + driver
              + "` needs the provider's transaction id for `"
              + reference
              + "`; inquire the payment first");
    }
    return transactionId;
  }
}
