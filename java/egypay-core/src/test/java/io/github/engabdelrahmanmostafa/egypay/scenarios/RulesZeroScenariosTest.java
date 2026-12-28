package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.usd;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.engabdelrahmanmostafa.egypay.Config;
import io.github.engabdelrahmanmostafa.egypay.Intents.GatewayOption;
import io.github.engabdelrahmanmostafa.egypay.Intents.Selection;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.conformance.Vectors;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.fees.Rule;
import io.github.engabdelrahmanmostafa.egypay.fees.Schedule;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.routing.Route.SkippedGateway;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentIntent;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the zero rules scenario (S-RULE-013: with no rules, routing is exactly 0.2's). */
class RulesZeroScenariosTest {
  /** The record of the 0.2 routing code (before routing rules), written by the Rust test. */
  static Json.Obj zeroRulesPin() {
    try {
      return (Json.Obj)
          JsonCodec.decode(
              Files.readAllBytes(Vectors.REPO.resolve("rust/tests/fixtures/zero_rules_0_2.json")));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static Config zeroRulesArea() {
    Map<String, String> vars = new LinkedHashMap<>();
    vars.put("EGYPAY_DRIVERS", "backup,spare,extra");
    vars.put("EGYPAY_BACKUP_DRIVER", "fake");
    vars.put("EGYPAY_BACKUP_SECRET", FakeGateway.TEST_SECRET);
    vars.put("EGYPAY_BACKUP_LABEL", "Backup cards");
    vars.put("EGYPAY_BACKUP_MAX_MINOR", "30000");
    vars.put("EGYPAY_SPARE_DRIVER", "fake");
    vars.put("EGYPAY_SPARE_SECRET", FakeGateway.TEST_SECRET);
    vars.put("EGYPAY_SPARE_ENABLED", "false");
    vars.put("EGYPAY_EXTRA_DRIVER", "fake");
    vars.put("EGYPAY_EXTRA_SECRET", FakeGateway.TEST_SECRET);
    vars.put("EGYPAY_EXTRA_METHODS", "card");
    vars.put("EGYPAY_ROUTE", "fake,backup");
    return Config.fromEnv(Helpers.mergeEnv(EgypayTest.env(), vars));
  }

  static Json optionRecord(GatewayOption o) {
    return Json.obj(
        "gateway", o.gateway(),
        "driver", o.driver(),
        "label", o.label(),
        "logo", o.logo(),
        "method", o.method(),
        "total", Json.of(o.total()),
        "surcharge", Json.of(o.surcharge()),
        "fees", Json.of(o.fees()),
        "min", Json.of(o.min()),
        "max", Json.of(o.max()),
        "available", o.available(),
        "reason", o.reason(),
        "provider_method", o.providerMethod() == null ? null : o.providerMethod().toJson(),
        "provider_charge", Json.of(o.providerCharge()),
        "provider_label", o.providerLabel());
  }

  static Json startedRecord(Supplier<StartedPayment> fn) {
    StartedPayment started;
    try {
      started = fn.get();
    } catch (EgypayException e) {
      return Json.obj("error", e.getMessage());
    }
    Json.Arr skipped = Json.arr();
    for (SkippedGateway s : started.skipped()) {
      skipped.add(
          Json.obj("gateway", s.gateway(), "reason", s.reason(), "stored", s.reference() != null));
    }
    Method method = started.payment().method();
    return Json.obj(
        "provider", started.payment().provider(),
        "amount", Json.of(started.payment().amount()),
        "method", method == null ? null : method.toJson(),
        "replayed", started.replayed(),
        "skipped", skipped);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-RULE-013")
  void zeroRulesReproduce02(Engine engine) {
    Json.Obj expected = zeroRulesPin();
    try (Harness h = Helpers.harness(engine, RulesZeroScenariosTest::zeroRulesArea)) {
      h.fake = h.egypay.fake("fake");
      FakeGateway primary = h.fake;
      for (String name : List.of("backup", "spare", "extra")) {
        h.egypay.fake(name);
      }
      h.egypay.setFees(
          new Schedule()
              .surcharge(Rule.fixed(500).forProvider("backup").forMethod("card"))
              .gateway(Rule.percentBps(200).named("card processing")));
      Payments payments = h.payments();
      Json.Obj record = Json.obj();

      java.util.function.Function<Money, Json> picker =
          amount -> {
            PaymentIntent intent = payments.createIntent(CheckoutRequest.of(amount), h.context);
            Json.Arr out = Json.arr();
            for (GatewayOption o : payments.options(intent.reference(), h.context)) {
              out.add(optionRecord(o));
            }
            return out;
          };
      record.put("picker_200", picker.apply(egp(20000)));
      record.put("picker_500", picker.apply(egp(50000)));
      record.put("picker_usd", picker.apply(usd(1000)));

      java.util.function.Function<Money, Json> routed =
          amount ->
              startedRecord(
                  () -> payments.checkoutRouted(CheckoutRequest.of(amount), null, h.context));
      record.put("routed", routed.apply(egp(10000)));
      record.put("routed_usd", routed.apply(usd(1000)));
      primary.failCheckouts(EgypayException.connectionRefused("fake"));
      record.put("routed_failover", routed.apply(egp(12000)));
      record.put("routed_over_max", routed.apply(egp(40000)));

      List<Selection> choices =
          List.of(
              Selection.of("backup").withMethod(Method.CARD),
              Selection.of("extra"),
              Selection.of("extra").withMethod(Method.CARD),
              Selection.of("spare"),
              Selection.of("paymob"),
              Selection.of("nope"));
      Json.Arr executed = Json.arr();
      for (Selection choice : choices) {
        PaymentIntent intent = payments.createIntent(CheckoutRequest.of(egp(20000)), h.context);
        executed.add(startedRecord(() -> payments.execute(intent.reference(), choice, h.context)));
      }
      record.put("execute", executed);

      // Compare by the JSON form.
      Json actual = JsonCodec.decode(JsonCodec.encode(record));
      Json.Obj actualObj = (Json.Obj) actual;
      for (String key : expected.keys()) {
        String diff = Vectors.diff(actualObj.get(key), expected.get(key));
        if (!diff.isEmpty()) {
          fail(key + " differs from 0.2: " + diff);
        }
      }
      assertEquals("", Vectors.diff(actual, expected));
    }
  }
}
