package io.github.engabdelrahmanmostafa.egypay.drivers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.engabdelrahmanmostafa.egypay.gateway.Action;
import io.github.engabdelrahmanmostafa.egypay.gateway.CardToken;
import io.github.engabdelrahmanmostafa.egypay.gateway.Checkout;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Inquiry;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.testing.TestConfigs;
import org.junit.jupiter.api.Test;

class FakeGatewayTest {
  private final Ctx ctx = Ctx.BACKGROUND;
  private final DriverConfig config = FakeGateway.config();

  @Test
  void isRegistered() {
    assertInstanceOf(FakeGateway.class, Drivers.lookup("fake"));
    assertEquals(FakeGateway.TEST_SECRET, TestConfigs.testConfig("fake").secret("secret"));
  }

  @Test
  void checkoutRedirectsOrGivesAReferenceCode() {
    FakeGateway g = new FakeGateway();
    Checkout c = g.checkout(ctx, config, new CheckoutRequest(Money.egp(10000)).reference("pay_x"));
    assertEquals(new Action.Redirect("https://fake.egypay.test/checkout/pay_x"), c.action());
    assertEquals("fake_pay_x", c.providerReference());
    assertEquals(Status.PENDING, c.status());
    Checkout k =
        g.checkout(
            ctx,
            config,
            new CheckoutRequest(Money.egp(10000))
                .reference("pay_kiosk")
                .method(Method.kiosk("aman")));
    Action.ReferenceCode code = assertInstanceOf(Action.ReferenceCode.class, k.action());
    assertEquals("900009007", code.code());
    assertEquals("kiosk", code.network());
    assertEquals(2, g.checkouts().size());
  }

  @Test
  void paidWebhooksVerifyAndParse() {
    FakeGateway g = new FakeGateway();
    IncomingRequest req = FakeGateway.paidWebhook("pay_x", Money.egp(10000));
    WebhookEvent e = g.parseWebhook(ctx, config, req);
    assertEquals(Status.PAID, e.status());
    assertEquals("evt_pay_x_paid", e.eventKey());
    assertEquals("fake_pay_x", e.providerReference());
    assertEquals("txn_pay_x", e.transactionId());
    assertEquals(Money.egp(10000), e.amount());

    IncomingRequest forged =
        IncomingRequest.post(req.body()).withHeader(FakeGateway.SIGNATURE_HEADER, "00");
    EgypayException bad =
        assertThrows(EgypayException.class, () -> g.parseWebhook(ctx, config, forged));
    assertEquals("invalid_signature", bad.codeString());
    EgypayException missing =
        assertThrows(
            EgypayException.class,
            () -> g.parseWebhook(ctx, config, IncomingRequest.post(req.body())));
    assertEquals("missing_signature", missing.codeString());

    WebhookEvent huge =
        g.parseWebhook(
            ctx,
            config,
            FakeGateway.webhook(
                FakeGateway.TEST_SECRET,
                Json.obj("status", "paid", "amount_minor", Json.num("99999999999999999999"))));
    assertNull(huge.amount());
  }

  @Test
  void refundsShowInInquiries() {
    FakeGateway g = new FakeGateway();
    g.checkout(
        ctx,
        config,
        new CheckoutRequest(Money.egp(10000)).reference("pay_r").option("save_card", true));
    PaymentRef ref = new PaymentRef("pay_r", "fake_pay_r", null, Money.egp(10000), null);
    assertEquals(Status.PENDING, g.inquire(ctx, config, ref).status());
    g.setStatus("pay_r", Status.PAID);
    Inquiry paid = g.inquire(ctx, config, ref);
    assertEquals("tok_pay_r", paid.card().token());
    g.refund(ctx, config, ref, RefundRequest.of(Money.egp(4000)));
    Inquiry partial = g.inquire(ctx, config, ref);
    assertEquals(Status.PARTIALLY_REFUNDED, partial.status());
    assertEquals(Money.egp(4000), partial.refunded());
    g.refund(ctx, config, ref, RefundRequest.of(Money.egp(6000)));
    assertEquals(Status.REFUNDED, g.inquire(ctx, config, ref).status());

    g.failNext(EgypayException.timedOut("fake"));
    assertThrows(EgypayException.class, () -> g.inquire(ctx, config, ref));
    assertEquals(Status.REFUNDED, g.inquire(ctx, config, ref).status());

    Checkout charged =
        g.chargeSaved(
            ctx,
            config,
            new CheckoutRequest(Money.egp(500)).reference("pay_s"),
            new CardToken("tok_pay_r"));
    assertEquals(Status.PAID, charged.status());
    assertEquals(1, g.savedCardCharges().size());
    assertThrows(
        EgypayException.class,
        () ->
            g.chargeSaved(
                ctx,
                config,
                new CheckoutRequest(Money.egp(500)).reference("pay_t"),
                new CardToken("x")));
  }
}
