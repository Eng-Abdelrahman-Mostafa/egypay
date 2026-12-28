package io.github.engabdelrahmanmostafa.egypay.drivers;

import io.github.engabdelrahmanmostafa.egypay.gateway.Action;
import io.github.engabdelrahmanmostafa.egypay.gateway.BaseGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Capabilities;
import io.github.engabdelrahmanmostafa.egypay.gateway.Checkout;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Header;
import io.github.engabdelrahmanmostafa.egypay.gateway.Http;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Inquiry;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationResult;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.ProviderResponse;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.ReturnOutcome;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import java.util.List;

/** Paymob's legacy Accept API: order, payment key, then an iframe, wallet or kiosk payment. */
public final class PaymobLegacyGateway extends BaseGateway {
  public PaymobLegacyGateway() {
    super("paymob_legacy");
  }

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("api_key", "hmac_secret"),
        List.of("integration_ids", "iframe_id", "base_url"),
        List.of("api_key", "hmac_secret", "integration_ids"));
  }

  @Override
  public Capabilities capabilities() {
    return PaymobGateway.capabilities(true);
  }

  private ProviderResponse pay(
      Ctx ctx, Http http, DriverConfig config, Json.Obj source, String token) {
    ProviderResponse response =
        http.postJson(
            ctx,
            PaymobGateway.base(config) + "/api/acceptance/payments/pay",
            List.of(),
            Json.obj("source", source, "payment_token", token));
    return http.ensure(response, PaymobGateway::errorFields);
  }

  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    Http http = new Http(config);
    String base = PaymobGateway.base(config);
    Method method = request.primaryMethod() != null ? request.primaryMethod() : Method.CARD;
    List<Json> ids = PaymobGateway.integrationIds(config, List.of(method));
    if (ids.isEmpty()) {
      throw EgypayException.notConfigured(config.name(), "integration_ids");
    }
    Json integration = ids.get(0);
    String token = PaymobGateway.authToken(ctx, http, config);
    List<Header> bearer = List.of(new Header("Authorization", "Bearer " + token));
    Json.Obj orderBody =
        Json.obj(
            "auth_token", token,
            "delivery_needed", false,
            "amount_cents", request.amount().minor(),
            "currency", request.amount().currency(),
            "merchant_order_id", request.reference(),
            "items", PaymobGateway.items(request.itemsOrTotal(), true));
    ProviderResponse order =
        http.ensure(
            http.postJson(ctx, base + "/api/ecommerce/orders", bearer, orderBody),
            PaymobGateway::errorFields);
    String orderId = JsonText.text(order.body(), "/id");
    if (orderId == null) {
      throw EgypayException.decode(config.name(), "the order has no id");
    }
    Json.Obj keyBody =
        Json.obj(
            "auth_token",
            token,
            "amount_cents",
            request.amount().minor(),
            "expiration",
            request.expiresIn() != null ? request.expiresIn() : 3600L,
            "order_id",
            orderId,
            "billing_data",
            PaymobGateway.billingData(request),
            "currency",
            request.amount().currency(),
            "integration_id",
            integration,
            "lock_order_when_paid",
            true);
    ProviderResponse key =
        http.ensure(
            http.postJson(ctx, base + "/api/acceptance/payment_keys", bearer, keyBody),
            PaymobGateway::errorFields);
    String paymentToken = JsonText.text(key.body(), "/token");
    if (paymentToken == null) {
      throw EgypayException.decode(config.name(), "the payment key response has no token");
    }
    Action action;
    Status status = Status.PENDING;
    Json last;
    switch (method.type()) {
      case "wallet" -> {
        String phone = request.optionString("wallet_phone");
        if (phone == null) {
          phone = request.customer().phone();
        }
        if (phone.trim().isEmpty()) {
          throw EgypayException.invalidRequest(
              "a wallet payment needs the customer's phone (or the `wallet_phone` option)");
        }
        ProviderResponse p =
            pay(
                ctx,
                http,
                config,
                Json.obj("identifier", phone, "subtype", "WALLET"),
                paymentToken);
        String url = JsonText.firstText(p.body(), "/redirect_url", "/iframe_redirection_url");
        if (url == null) {
          throw EgypayException.decode(config.name(), "the wallet response has no redirect_url");
        }
        action = Action.redirect(url);
        status = Status.REQUIRES_ACTION;
        last = p.body();
      }
      case "kiosk", "fawry_reference" -> {
        ProviderResponse p =
            pay(
                ctx,
                http,
                config,
                Json.obj("identifier", "AGGREGATOR", "subtype", "AGGREGATOR"),
                paymentToken);
        String code = JsonText.firstText(p.body(), "/data/bill_reference", "/bill_reference");
        if (code == null) {
          throw EgypayException.decode(config.name(), "the kiosk response has no bill_reference");
        }
        action = Action.referenceCode(code, "kiosk", null, null);
        last = p.body();
      }
      default -> {
        String frame = config.require("iframe_id");
        action =
            Action.iframe(
                base + "/api/acceptance/iframes/" + frame + "?payment_token=" + paymentToken);
        last = key.body();
      }
    }
    return new Checkout(
        config.name(),
        request.reference(),
        orderId,
        status,
        action,
        request.amount(),
        http.redact(Json.obj("order", orderBody, "payment_key", keyBody)),
        http.redact(Json.obj("order", order.body(), "payment", last)));
  }

  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    return PaymobGateway.inquireOrder(ctx, config, payment);
  }

  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    return PaymobGateway.refundTransaction(ctx, config, payment, request, true);
  }

  @Override
  public OperationResult voidPayment(Ctx ctx, DriverConfig config, PaymentRef payment) {
    return PaymobGateway.voidTransaction(ctx, config, payment, true);
  }

  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    return PaymobGateway.parseTransactionCallback(config, request);
  }

  @Override
  public ReturnOutcome verifyReturn(Ctx ctx, DriverConfig config, IncomingRequest request) {
    return PaymobGateway.parseReturn(config, request);
  }
}
