package io.github.engabdelrahmanmostafa.egypay.testing;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.OutgoingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Transport;
import io.github.engabdelrahmanmostafa.egypay.gateway.TransportException;
import io.github.engabdelrahmanmostafa.egypay.gateway.TransportResponse;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * A transport that answers provider requests from canned responses (recorded fixtures or bodies a
 * test gives); any other request fails. Use it as the transport of the context payments run with
 * ({@link Ctx#withTransport}).
 *
 * <p>Fixtures are read from the class path ({@code
 * io/github/engabdelrahmanmostafa/egypay/fixtures/}) or, when the system property {@code
 * egypay.fixtures} names a directory, from there.
 */
public final class FakeProvider implements Transport {
  /** A recorded fixture and the URL pattern it answers ("" for fixtures answered by hand). */
  public record Fixture(String path, String pattern) {}

  /**
   * Each recorded provider fixture and the URL pattern it answers ({@code *} is any run of
   * characters). More specific patterns come first: the first matching pattern answers.
   */
  public static final List<Fixture> FIXTURES =
      List.of(
          new Fixture("paymob/auth_tokens.json", "*/api/auth/tokens"),
          new Fixture("paymob/intention.json", "*/v1/intention/"),
          new Fixture(
              "paymob/transaction_inquiry.json", "*/api/ecommerce/orders/transaction_inquiry"),
          new Fixture("paymob/orders.json", "*/api/ecommerce/orders"),
          new Fixture("paymob/payment_keys.json", "*/api/acceptance/payment_keys"),
          new Fixture("paymob/pay.json", "*/api/acceptance/payments/pay"),
          new Fixture("paymob/refund.json", "*/api/acceptance/void_refund/refund"),
          new Fixture("paymob/void.json", "*/api/acceptance/void_refund/void"),
          new Fixture("paymob/webhook_paid.json", ""),
          new Fixture("fawry/charge.json", "*/ECommerceWeb/Fawry/payments/charge"),
          new Fixture("fawry/status.json", "*/ECommerceWeb/Fawry/payments/status/v2*"),
          new Fixture("fawry/refund.json", "*/ECommerceWeb/Fawry/payments/refund"),
          new Fixture("fawry/cancel.json", "*/ECommerceWeb/api/orders/cancel-unpaid-order"),
          new Fixture("fawry/init.json", "*/fawrypay-api/api/payments/init"),
          new Fixture("fawry/webhook_paid.json", ""),
          new Fixture("kashier/session_payment.json", "*/v3/payment/sessions/*/payment"),
          new Fixture("kashier/session.json", "*/v3/payment/sessions"),
          new Fixture("kashier/refund.json", "*/v3/orders/*"),
          new Fixture("kashier/pay_with_token.json", "*/v3/orders"),
          new Fixture("kashier/transactions.json", "*/v2/aggregator/transactions*"),
          new Fixture("kashier/cards_customer.json", "*/v3/cards/customer*"),
          new Fixture("kashier/webhook_paid.json", ""),
          new Fixture("geidea/session.json", "*/payment-intent/api/v2/direct/session"),
          new Fixture("geidea/order.json", "*/pgw/api/v1/direct/order/*"),
          new Fixture("geidea/refund.json", "*/pgw/api/v2/direct/refund"),
          new Fixture("geidea/void.json", "*/pgw/api/v3/direct/void"),
          new Fixture("geidea/cancel.json", "*/pgw/api/v1/direct/cancel"),
          new Fixture("geidea/webhook_paid.json", ""),
          new Fixture("paysky/filter_transactions.json", "*/FilterTransactions*"),
          new Fixture("paysky/webhook_paid.json", ""),
          new Fixture("opay/create.json", "*/api/v1/international/cashier/create"),
          new Fixture("opay/status.json", "*/api/v1/international/cashier/status"),
          new Fixture("opay/refund.json", "*/api/v1/international/payment/refund/create"),
          new Fixture("opay/webhook_paid.json", ""),
          new Fixture("fawaterak/invoice_init_pay.json", "*/api/v2/invoiceInitPay"),
          new Fixture("fawaterak/invoice_data.json", "*/api/v2/getInvoiceData/*"),
          new Fixture("fawaterak/webhook_paid.json", ""),
          new Fixture("paytabs/request.json", "*/payment/request"),
          new Fixture("paytabs/query.json", "*/payment/query"),
          new Fixture("paytabs/follow_up.json", ""),
          new Fixture("paytabs/webhook_paid.json", ""),
          new Fixture("xpay/checkout_session_paid.json", "*/checkout/sessions/*"),
          new Fixture("xpay/checkout_session.json", "*/checkout/sessions"),
          new Fixture("xpay/refund.json", "*/refunds"),
          new Fixture("xpay/cancel.json", "*/payment-intents/*/cancel"),
          new Fixture("xpay/webhook_paid.json", ""),
          new Fixture("myfatoorah/payment.json", "*/v3/payments"),
          new Fixture("myfatoorah/invoice.json", "*/v3/invoices/*"),
          new Fixture("myfatoorah/refund.json", "*/v3/refunds"),
          new Fixture("myfatoorah/initiate_payment.json", "*/v2/InitiatePayment"),
          new Fixture("myfatoorah/refund_status.json", "*/v2/GetRefundStatus"),
          new Fixture("myfatoorah/webhook_paid.json", ""),
          new Fixture("myfatoorah/webhook_refund.json", ""),
          new Fixture("stripe/payment_intent_cancel.json", "*/v1/payment_intents/*/cancel"),
          new Fixture("stripe/payment_intent.json", "*/v1/payment_intents"),
          new Fixture("stripe/checkout_session_paid.json", "*/v1/checkout/sessions/*"),
          new Fixture("stripe/checkout_session.json", "*/v1/checkout/sessions"),
          new Fixture("stripe/refund.json", "*/v1/refunds"),
          new Fixture("stripe/webhook_paid.json", ""),
          new Fixture("stripe/webhook_dispute.json", ""),
          new Fixture("paypal/oauth_token.json", "*/v1/oauth2/token"),
          new Fixture("paypal/order_capture.json", "*/v2/checkout/orders/*/capture"),
          new Fixture("paypal/order.json", "*/v2/checkout/orders/*"),
          new Fixture("paypal/order_create.json", "*/v2/checkout/orders"),
          new Fixture("paypal/refund.json", "*/v2/payments/captures/*/refund"));

  private record Canned(Pattern pattern, int status, byte[] body) {}

  private final List<Canned> responses = new ArrayList<>();
  private final List<OutgoingRequest> requests = new ArrayList<>();

  /** {@code *} matches any run of characters; everything else literally. */
  public static Pattern urlPattern(String pattern) {
    StringBuilder sb = new StringBuilder("^");
    String[] parts = pattern.split("\\*", -1);
    for (int i = 0; i < parts.length; i++) {
      if (i > 0) {
        sb.append(".*");
      }
      sb.append(Pattern.quote(parts[i]));
    }
    return Pattern.compile(sb.append("$").toString(), Pattern.DOTALL);
  }

  /** Answer requests whose URL matches pattern with body (status 200). */
  public FakeProvider respond(String pattern, String body) {
    return respondStatus(pattern, 200, body.getBytes(StandardCharsets.UTF_8));
  }

  /** Answer requests whose URL matches pattern with a JSON body (status 200). */
  public FakeProvider respond(String pattern, Json body) {
    return respondStatus(pattern, 200, JsonCodec.encodeBytes(body));
  }

  /** Answer requests whose URL matches pattern with status and body. */
  public synchronized FakeProvider respondStatus(String pattern, int status, byte[] body) {
    responses.add(new Canned(urlPattern(pattern), status, body.clone()));
    return this;
  }

  @Override
  public synchronized TransportResponse send(Ctx ctx, OutgoingRequest request)
      throws TransportException {
    requests.add(request);
    for (Canned r : responses) {
      if (r.pattern.matcher(request.url()).matches()) {
        return new TransportResponse(r.status, r.body.clone());
      }
    }
    throw new TransportException("stray request to " + request.url() + " (no fixture answers it)");
  }

  /** Every request sent, in order. */
  public synchronized List<OutgoingRequest> sent() {
    return List.copyOf(requests);
  }

  /** A recorded fixture by path ("paymob/intention.json"), parsed (null when missing). */
  public static Json fixture(String path) {
    String dir = System.getProperty("egypay.fixtures");
    try {
      if (dir != null && !dir.isBlank()) {
        Path p = Path.of(dir).resolve(path);
        if (Files.isRegularFile(p)) {
          return JsonCodec.decode(Files.readAllBytes(p));
        }
      }
      try (InputStream in =
          FakeProvider.class.getResourceAsStream(
              "/io/github/engabdelrahmanmostafa/egypay/fixtures/" + path)) {
        return in == null ? null : JsonCodec.decode(in.readAllBytes());
      }
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  /**
   * A provider answering driver's API with its recorded fixtures (paymob_legacy answers from the
   * paymob fixtures); fixtures that can't be found are left out.
   */
  public static FakeProvider forDriver(String driver) {
    String folder = driver.equals("paymob_legacy") ? "paymob" : driver;
    FakeProvider p = new FakeProvider();
    for (Fixture f : FIXTURES) {
      if (f.pattern().isEmpty() || !f.path().startsWith(folder + "/")) {
        continue;
      }
      Json body = fixture(f.path());
      if (body != null) {
        p.respond(f.pattern(), body);
      }
    }
    return p;
  }
}
