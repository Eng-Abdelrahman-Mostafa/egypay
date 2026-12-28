package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.PIPELINE_REFERENCE;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.expectCode;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.find;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.paidOnce;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.raceWebhooks;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.refundOf;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentSucceeded;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationStatus;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentRefund;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.testing.FakeProvider;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import io.github.engabdelrahmanmostafa.egypay.testing.TestConfigs;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the extended race scenarios (go/scenarios_race_ext_test.go). */
class RaceExtScenariosTest {
  static Harness myFatoorah(Engine engine) {
    return Helpers.harness(engine, TestConfigs.testEnv("myfatoorah", null));
  }

  /** MyFatoorah's API from its fixtures, with the refund-status endpoint answering refundStatus. */
  static FakeProvider myFatoorahRefundStatus(String refundStatus) {
    return Helpers.providerWith(
        "myfatoorah", List.<String[]>of(new String[] {"*/v2/GetRefundStatus", refundStatus}), null);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-010")
  void parallelMyFatoorahWebhooksSettleOnce(Engine engine) {
    try (Harness h = myFatoorah(engine)) {
      h.context = h.context.withTransport(FakeProvider.forDriver("myfatoorah"));
      String reference =
          h.payments()
              .checkout(
                  "myfatoorah",
                  CheckoutRequest.of(egp(10000)).reference(PIPELINE_REFERENCE),
                  h.context)
              .payment()
              .reference();
      IncomingRequest webhook =
          TestConfigs.signedWebhook(
              TestConfigs.testConfig("myfatoorah"),
              FakeProvider.fixture("myfatoorah/webhook_paid.json"));
      raceWebhooks(h, "myfatoorah", webhook, reference);
      paidOnce(h, reference);
      assertEquals(1, h.events.count(PaymentSucceeded.class));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-012")
  void parallelMyFatoorahRefundWebhooksCountOnce(Engine engine) {
    try (Harness h = myFatoorah(engine)) {
      Ctx base = h.context;
      DriverConfig config = TestConfigs.testConfig("myfatoorah");
      h.context =
          base.withTransport(
              myFatoorahRefundStatus(
                  "{\"IsSuccess\": true, \"Data\": {\"RefundStatusResult\": []}}"));
      h.payments()
          .checkout(
              "myfatoorah",
              CheckoutRequest.of(egp(10000)).reference(PIPELINE_REFERENCE),
              h.context);
      IncomingRequest paid =
          TestConfigs.signedWebhook(config, FakeProvider.fixture("myfatoorah/webhook_paid.json"));
      assertEquals(
          200, h.payments().handleWebhook("myfatoorah", paid, h.context).status(), "paid webhook");
      // MyFatoorah takes the refund for review.
      PaymentRefund refund =
          h.payments().refund(PIPELINE_REFERENCE, refundOf(2500, "rf_mf"), h.context);
      assertEquals("pending", refund.status());

      // Approved: the signed refund webhook, delivered many times at once, and the refund status
      // now listing it.
      h.context =
          base.withTransport(
              myFatoorahRefundStatus(
                  "{\"IsSuccess\": true, \"Data\": {\"RefundStatusResult\": [\n"
                      + "\t\t\t{\"RefundId\": 309963, \"RefundStatus\": \"Refunded\","
                      + " \"RefundAmount\": 25, \"BaseCurrency\": \"EGP\"}]}}"));
      IncomingRequest webhook =
          TestConfigs.signedWebhook(config, FakeProvider.fixture("myfatoorah/webhook_refund.json"));
      raceWebhooks(h, "myfatoorah", webhook, PIPELINE_REFERENCE);
      PaymentTransaction payment = find(h, PIPELINE_REFERENCE);
      assertEquals(Status.PARTIALLY_REFUNDED, payment.status());
      assertEquals(2500, payment.refunded().minor());
      long rows =
          h.db
              .table(Store.EVENTS)
              .where("payment_transaction_id", payment.id())
              .where("to_status", "partially_refunded")
              .count();
      assertEquals(1, rows);

      // The application records its own refund's outcome: the total stays 2500, not 5000.
      h.payments().completeRefund("rf_mf", OperationStatus.SUCCEEDED, "309963", h.context);
      payment = find(h, PIPELINE_REFERENCE);
      assertEquals(2500, payment.refunded().minor());
      assertEquals(7500, payment.refundable().minor());
      expectCode(
          "refund_exceeds_paid",
          () -> h.payments().refund(PIPELINE_REFERENCE, refundOf(7501, ""), h.context));
    }
  }
}
