package io.github.engabdelrahmanmostafa.egypay.gateway;

import java.util.List;
import java.util.Map;

/** The defaults of the optional operations. */
public abstract class BaseGateway implements Gateway {
  protected final String driverName;

  protected BaseGateway(String driverName) {
    this.driverName = driverName;
  }

  @Override
  public String name() {
    return driverName;
  }

  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    throw EgypayException.unsupported(driverName, Operation.REFUND);
  }

  @Override
  public OperationResult voidPayment(Ctx ctx, DriverConfig config, PaymentRef payment) {
    throw EgypayException.unsupported(driverName, Operation.VOID);
  }

  @Override
  public OperationResult capture(Ctx ctx, DriverConfig config, PaymentRef payment, Money amount) {
    throw EgypayException.unsupported(driverName, Operation.CAPTURE);
  }

  @Override
  public OperationResult cancel(Ctx ctx, DriverConfig config, PaymentRef payment) {
    throw EgypayException.unsupported(driverName, Operation.CANCEL);
  }

  @Override
  public Checkout chargeSaved(
      Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken card) {
    throw EgypayException.unsupported(driverName, Operation.CHARGE_SAVED_CARD);
  }

  @Override
  public Inquiry complete(Ctx ctx, DriverConfig config, PaymentRef payment) {
    throw EgypayException.unsupported(driverName, Operation.COMPLETE);
  }

  @Override
  public List<ProviderMethod> providerMethods(Ctx ctx, DriverConfig config, Money amount) {
    return List.of();
  }

  @Override
  public boolean claimsWebhook(IncomingRequest request) {
    return true;
  }

  @Override
  public long webhookTolerance() {
    return 0;
  }

  @Override
  public ReturnOutcome verifyReturn(Ctx ctx, DriverConfig config, IncomingRequest request) {
    return defaultReturn(request);
  }

  @Override
  public WebhookAck webhookAck() {
    return WebhookAck.defaults();
  }

  /** Sorted keys of a map (by UTF-16 code units, like the reference implementation). */
  public static List<String> sortedKeys(Map<String, ?> m) {
    List<String> keys = new java.util.ArrayList<>(m.keySet());
    java.util.Collections.sort(keys);
    return keys;
  }

  /** Read reference, merchantOrderId, merchantRefNumber or merchant_order_id, unverified. */
  public static ReturnOutcome defaultReturn(IncomingRequest request) {
    Map<String, String> fields = request.fields();
    String reference = null;
    for (String key :
        List.of("reference", "merchantOrderId", "merchantRefNumber", "merchant_order_id")) {
      String v = fields.get(key);
      if (v != null) {
        if (!v.isEmpty()) {
          reference = v;
        }
        break;
      }
    }
    return new ReturnOutcome(reference, null, false);
  }
}
