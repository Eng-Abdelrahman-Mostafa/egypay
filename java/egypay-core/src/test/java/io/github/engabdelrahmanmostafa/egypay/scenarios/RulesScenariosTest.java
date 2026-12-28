package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.expectCode;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.find;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.usd;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.Commands;
import io.github.engabdelrahmanmostafa.egypay.Config;
import io.github.engabdelrahmanmostafa.egypay.EgypayPackage;
import io.github.engabdelrahmanmostafa.egypay.Intents.GatewayOption;
import io.github.engabdelrahmanmostafa.egypay.Intents.Selection;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.Routes;
import io.github.engabdelrahmanmostafa.egypay.RulesSources;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.fx.Fx;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Customer;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.routing.Context;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.Candidate;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.Decision;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.TraceStep;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.MergedRule;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.MergedRules;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RuleEntry;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RuleSet;
import io.github.engabdelrahmanmostafa.egypay.routing.RulesJson;
import io.github.engabdelrahmanmostafa.egypay.routing.Validate.Report;
import io.github.engabdelrahmanmostafa.egypay.store.Intents;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentIntent;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentRefund;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the routing rules scenarios (go/scenarios_rules_test.go: S-RULE-001..012). */
class RulesScenariosTest {
  /** twoRules: fake takes Egyptian customers in EGP; intl (a fake that only takes USD) the rest. */
  static final String TWO_RULES =
      """
      {
        "version": "1",
        "rules": [
          { "id": "egypt", "kind": "route",
            "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
            "then": { "gateways": [ { "gateway": "fake" } ], "currency": "base" } },
          { "id": "world", "kind": "route", "priority": "-1",
            "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
            "then": { "gateways": [ { "gateway": "intl", "currency": "USD" } ], "country_sensitive": true } }
        ],
        "default": { "use": "settings_route" }
      }""";

  static Map<String, String> rulesEnv(Map<String, String> extra) {
    Map<String, String> vars = new LinkedHashMap<>();
    vars.put("EGYPAY_DRIVERS", "intl");
    vars.put("EGYPAY_INTL_DRIVER", "fake");
    vars.put("EGYPAY_INTL_SECRET", FakeGateway.TEST_SECRET);
    vars.put("EGYPAY_INTL_CURRENCIES", "USD");
    vars.put("EGYPAY_FX_RATES", "USD:EGP=48.25");
    return Helpers.mergeEnv(Helpers.mergeEnv(EgypayTest.env(), vars), extra);
  }

  static Supplier<Config> rulesArea(Map<String, String> extra) {
    return () -> Config.fromEnv(rulesEnv(extra == null ? Map.of() : extra));
  }

  static Supplier<Config> withTwoRules() {
    return rulesArea(Map.of("EGYPAY_ROUTING_RULES", TWO_RULES));
  }

  static CheckoutRequest countryOrder(long minor, String country) {
    CheckoutRequest request = CheckoutRequest.of(egp(minor));
    if (!country.isEmpty()) {
      Customer c = request.customer() == null ? new Customer() : request.customer();
      request.customer(c.country(country));
    }
    return request;
  }

  static void checkouts(FakeGateway g, int want, String what) {
    assertEquals(want, g.checkouts().size(), what + ": checkout calls");
  }

  static FakeGateway[] rulesFakes(Harness h) {
    h.fake = h.egypay.fake("fake");
    return new FakeGateway[] {h.fake, h.egypay.fake("intl")};
  }

  static GatewayOption optionOf(List<GatewayOption> options, String gateway) {
    for (GatewayOption o : options) {
      if (o.gateway().equals(gateway)) {
        return o;
      }
    }
    return null;
  }

  static boolean sameMoney(Money got, Money want) {
    return got != null && got.minor() == want.minor() && got.currency().equals(want.currency());
  }

  static RuleSet mustRules(String text) {
    return RulesJson.parseRuleSet(text);
  }

  /** A request to the routing admin routes, with the x-admin header when admin. */
  static Routes.Response adminRequest(
      Harness h, String method, String path, String body, boolean admin) {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("content-type", "application/json");
    if (admin) {
      headers.put("x-admin", "yes");
    }
    return h.egypay.serve(
        Routes.Request.of(method, path, headers, body.getBytes(StandardCharsets.UTF_8)), h.context);
  }

  static Json.Obj decodeBody(Routes.Response response) {
    return (Json.Obj) JsonCodec.decode(response.body());
  }

  static void expectStatus(int got, int want, String what) {
    assertEquals(want, got, what);
  }

  static Harness harness(Engine engine, Supplier<Config> c) {
    return Helpers.harness(engine, c);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-RULE-001")
  void anEgyptianCustomerPaysLocally(Engine engine) {
    try (Harness h = harness(engine, withTwoRules())) {
      FakeGateway[] f = rulesFakes(h);
      StartedPayment started =
          h.payments().checkoutRouted(countryOrder(100000, "EG"), null, h.context);
      PaymentTransaction p = started.payment();
      assertEquals("fake", p.provider());
      assertTrue(sameMoney(p.amount(), egp(100000)));
      assertNull(p.baseAmount());
      assertEquals("egypt", p.routingRule());
      assertEquals("EG", started.intent().country());
      assertNotNull(started.intent().rulesHash());
      checkouts(f[0], 1, "fake");
      checkouts(f[1], 0, "intl");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-RULE-002")
  void aForeignCustomerPaysInUsd(Engine engine) {
    try (Harness h = harness(engine, withTwoRules())) {
      FakeGateway[] f = rulesFakes(h);
      Payments payments = h.payments();
      PaymentTransaction p =
          payments.checkoutRouted(countryOrder(100000, "de"), null, h.context).payment();
      // 1000.00 EGP at 48.25 EGP per USD is 20.7253… USD: 20.73, half-up to the cent.
      assertEquals("intl", p.provider());
      assertTrue(sameMoney(p.amount(), usd(2073)), String.valueOf(p.amount()));
      assertTrue(sameMoney(p.baseAmount(), egp(100000)));
      assertNotNull(p.fxQuoteId());
      assertEquals("world", p.routingRule());
      checkouts(f[0], 0, "fake");
      expectStatus(
          h.post("/egypay/webhooks/intl", FakeGateway.paidWebhook(p.reference(), p.amount()))
              .status(),
          200,
          "paid webhook");
      assertEquals(Status.PAID, find(h, p.reference()).status());

      // Another foreign order, answered with the intent's EGP amount: a mismatch.
      PaymentTransaction other =
          payments.checkoutRouted(countryOrder(50000, "FR"), null, h.context).payment();
      h.post("/egypay/webhooks/intl", FakeGateway.paidWebhook(other.reference(), egp(50000)));
      assertNotEquals(
          Status.PAID,
          find(h, other.reference()).status(),
          "a webhook in the wrong currency settled the payment");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-RULE-003")
  void theRateStaysLockedOnTheIntent(Engine engine) {
    try (Harness h = harness(engine, withTwoRules())) {
      rulesFakes(h);
      Payments payments = h.payments();
      PaymentIntent intent =
          payments.createIntent(countryOrder(100000, "US").idempotencyKey("order-7"), h.context);
      GatewayOption first = optionOf(payments.options(intent.reference(), h.context), "intl");
      assertNotNull(first);
      assertEquals(2073, first.total().minor());
      assertTrue(sameMoney(first.baseAmount(), egp(100000)));
      assertNotNull(first.rate());

      // The rate source moves; the intent keeps its quote.
      h.egypay.setRates(Fx.parseStaticRates("USD:EGP=50"));
      GatewayOption again = optionOf(payments.options(intent.reference(), h.context), "intl");
      assertNotNull(again);
      assertEquals(2073, again.total().minor());
      Decision decision = payments.decision(intent.reference(), h.context);
      assertNotNull(decision);
      assertEquals("world", decision.routeRule);
      Candidate candidate = decision.candidate("intl");
      assertNotNull(candidate);
      assertNotNull(candidate.quote);

      // A fresh intent gets the new rate.
      PaymentIntent other = payments.createIntent(countryOrder(100000, "US"), h.context);
      GatewayOption fresh = optionOf(payments.options(other.reference(), h.context), "intl");
      assertNotNull(fresh);
      assertEquals(2000, fresh.total().minor());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-RULE-004")
  void anUnknownCountryTakesTheDefaultRoute(Engine engine) {
    try (Harness h = harness(engine, withTwoRules())) {
      FakeGateway[] f = rulesFakes(h);
      Payments payments = h.payments();
      StartedPayment started = payments.checkoutRouted(countryOrder(100000, ""), null, h.context);
      assertEquals("fake", started.payment().provider());
      assertNull(started.payment().routingRule());
      checkouts(f[0], 1, "fake");
      checkouts(f[1], 0, "intl");
      Decision decision = payments.decision(started.intent().reference(), h.context);
      assertNotNull(decision);
      assertNull(decision.country.value);
      for (TraceStep step : decision.steps) {
        assertFalse(step.matched(), "matched step " + step.rule());
      }
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-RULE-005")
  void executeRefusesAGatewayTheDecisionDoesNotOffer(Engine engine) {
    String rules =
        """
        { "version": "1", "rules": [
            { "id": "no-intl-for-egypt", "kind": "constrain",
              "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
              "then": { "deny": ["intl"] } } ] }""";
    try (Harness h = harness(engine, rulesArea(Map.of("EGYPAY_ROUTING_RULES", rules)))) {
      FakeGateway[] f = rulesFakes(h);
      Payments payments = h.payments();
      PaymentIntent intent = payments.createIntent(countryOrder(10000, "EG"), h.context);
      RuntimeException error =
          EgypayTest.rejection(
              () -> payments.execute(intent.reference(), Selection.of("intl"), h.context));
      EgypayException e = assertInstanceOf(EgypayException.class, error);
      assertEquals("not_allowed", e.codeString());
      assertEquals(403, e.webhookStatus());
      checkouts(f[1], 0, "intl");
      GatewayOption denied = optionOf(payments.options(intent.reference(), h.context), "intl");
      assertNotNull(denied);
      assertFalse(denied.available());
      assertEquals("denied_by:no-intl-for-egypt", denied.reason());
      StartedPayment started =
          payments.execute(intent.reference(), Selection.of("fake"), h.context);
      assertEquals("fake", started.payment().provider());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-RULE-006")
  void aLockedCentralRuleBeatsTheTenants(Engine engine) {
    try (Harness h = harness(engine, rulesArea(null))) {
      FakeGateway[] f = rulesFakes(h);
      RuleSet central =
          mustRules(
              """
              { "version": "1", "rules": [
                  { "id": "sanctions", "kind": "constrain", "locked": true,
                    "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "US" } ] },
                    "then": { "deny": ["intl"] } },
                  { "id": "world", "kind": "route",
                    "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
                    "then": { "gateways": [ { "gateway": "fake" } ] } } ] }""");
      // The tenant replaces both: the unlocked route is theirs, the locked rule stays.
      RuleSet tenant =
          mustRules(
              """
              { "version": "1", "rules": [
                  { "id": "sanctions", "enabled": false },
                  { "id": "world", "kind": "route",
                    "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
                    "then": { "gateways": [ { "gateway": "intl", "currency": "USD" }, { "gateway": "fake" } ] } } ] }""");
      h.egypay.setRulesSources(RulesSources.staticRules().central(central).tenant("7", tenant));
      // The tenant's own merchant accounts.
      h.egypay.resolveCredentialsWith(
          (ctx, owner, name, base) ->
              base.driver(name).credential("secret", FakeGateway.TEST_SECRET));
      Payments payments = h.payments().scope(Scope.tenant("7"));

      StartedPayment german = payments.checkoutRouted(countryOrder(50000, "DE"), null, h.context);
      assertEquals("intl", german.payment().provider());
      assertEquals("USD", german.payment().amount().currency());
      StartedPayment american = payments.checkoutRouted(countryOrder(50000, "US"), null, h.context);
      assertEquals("fake", american.payment().provider());
      Decision decision = payments.decision(american.intent().reference(), h.context);
      assertEquals(List.of("sanctions"), decision.constraints);
      boolean droppedIntl = false;
      List<String> dropped = new ArrayList<>();
      for (Candidate c : decision.dropped) {
        dropped.add(c.gateway + ":" + c.reason);
        if (c.gateway.equals("intl") && "denied_by:sanctions".equals(c.reason)) {
          droppedIntl = true;
        }
      }
      assertTrue(droppedIntl, dropped.toString());
      checkouts(f[1], 1, "intl");
      checkouts(f[0], 1, "fake");
      Report report = payments.validateRoutingRules(h.context);
      assertTrue(
          report.warnings.stream()
              .anyMatch(
                  d -> d.code().equals("locked_override_ignored") && "sanctions".equals(d.rule())),
          report.warnings.toString());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-RULE-007")
  void anIntentOpenedBeforeAnyRuleIsDecidedWhenUsed(Engine engine) {
    try (Harness h = harness(engine, rulesArea(null))) {
      rulesFakes(h);
      Payments payments = h.payments();
      PaymentIntent intent = payments.createIntent(countryOrder(100000, "FR"), h.context);
      assertNull(intent.rulesHash(), "an intent without rules has a rules hash");
      assertNull(payments.decision(intent.reference(), h.context));

      // Rules arrive; the open intent is decided the next time it is used.
      h.egypay.setRulesSources(RulesSources.staticRules().central(mustRules(TWO_RULES)));
      GatewayOption option = optionOf(payments.options(intent.reference(), h.context), "intl");
      assertNotNull(option);
      assertTrue(option.available());
      PaymentIntent stored = payments.intent(intent.reference(), h.context);
      assertNotNull(stored);
      assertEquals("FR", stored.country());
      assertNotNull(stored.rulesHash());
      StartedPayment started =
          payments.execute(intent.reference(), Selection.of("intl"), h.context);
      assertTrue(sameMoney(started.payment().amount(), usd(2073)));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-RULE-008")
  void simulateExplainsWithoutStoring(Engine engine) {
    try (Harness h = harness(engine, withTwoRules())) {
      rulesFakes(h);
      long quotes = h.count(Intents.QUOTES);
      long intents = h.count(Store.INTENTS);
      Decision decision =
          h.payments().simulate(Context.newContext(egp(100000)).withCountry("SA"), h.context);
      assertEquals("world", decision.routeRule);
      Candidate candidate = decision.candidate("intl");
      assertNotNull(candidate);
      assertTrue(sameMoney(candidate.amount, usd(2073)));
      assertNull(candidate.quote);
      Json.Obj route = (Json.Obj) decision.trace().get("route");
      assertEquals("world", route.string("rule"));
      assertEquals(quotes, h.count(Intents.QUOTES), "simulate stored a quote");
      assertEquals(intents, h.count(Store.INTENTS), "simulate stored an intent");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-RULE-009")
  void unreadableConfiguredRulesFailClosed(Engine engine) {
    try (Harness h = harness(engine, rulesArea(Map.of("EGYPAY_ROUTING_RULES", "{ not json")))) {
      FakeGateway[] f = rulesFakes(h);
      expectCode(
          "config", () -> h.payments().checkoutRouted(countryOrder(10000, "EG"), null, h.context));
      checkouts(f[0], 0, "fake");
      checkouts(f[1], 0, "intl");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-RULE-010")
  void aBaseCurrencyRefundTakesTheProportionalShare(Engine engine) {
    try (Harness h = harness(engine, withTwoRules())) {
      rulesFakes(h);
      Payments payments = h.payments();
      PaymentTransaction p =
          payments.checkoutRouted(countryOrder(100000, "GB"), null, h.context).payment();
      expectStatus(
          h.post("/egypay/webhooks/intl", FakeGateway.paidWebhook(p.reference(), p.amount()))
              .status(),
          200,
          "paid webhook");
      assertTrue(sameMoney(p.amount(), usd(2073)));
      // A third of the order (333.33 EGP) is 6.91 USD of 20.73; the rest takes 13.82.
      PaymentRefund first =
          payments.refundInBase(p.reference(), egp(33333), RefundRequest.of(egp(0)), h.context);
      assertEquals(691, first.amountMinor());
      assertEquals("USD", first.currency());
      assertEquals(33333L, first.baseAmountMinor());
      PaymentRefund rest =
          payments.refundInBase(p.reference(), egp(66667), RefundRequest.of(egp(0)), h.context);
      assertEquals(1382, rest.amountMinor());
      List<Row> rows = h.db.table(Store.REFUNDS).orderBy("id").get();
      assertEquals(2, rows.size());
      assertEquals(
          2073, rows.get(0).longValue("amount_minor") + rows.get(1).longValue("amount_minor"));
      assertNotNull(rows.get(0).longOrNull("base_amount_minor"));
      assertEquals(33333, rows.get(0).longValue("base_amount_minor"));
    }
  }

  /** An application on a fresh SQLite database, migrated (Go's newApp). */
  record App(EgypayPackage pkg, TestDatabases.FreshDatabase db) implements AutoCloseable {
    @Override
    public void close() {
      db.close();
    }
  }

  static App newApp(Map<String, String> extra) {
    TestDatabases.FreshDatabase db = TestDatabases.fresh(Engine.SQLITE);
    EgypayPackage pkg =
        EgypayPackage.builder().env(rulesEnv(extra)).database(db.database()).build();
    pkg.migrate();
    return new App(pkg, db);
  }

  static void succeeds(EgypayPackage pkg, String line, String... contains) {
    Commands.Result result = pkg.command(line);
    assertEquals(0, result.exitCode(), result.output());
    for (String text : contains) {
      assertTrue(result.output().contains(text), "`" + text + "` in:\n" + result.output());
    }
  }

  @Test
  @Scenario("S-RULE-011")
  void theRoutingCommands() {
    try (App app = newApp(Map.of("EGYPAY_ROUTING_RULES", TWO_RULES))) {
      app.pkg().egypay().fake("fake");
      app.pkg().egypay().fake("intl");
      succeeds(
          app.pkg(),
          "egypay:routing:simulate --amount 1000.00 --country DE",
          "rule world",
          "intl",
          "20.73 USD");
      succeeds(
          app.pkg(),
          "egypay:routing:simulate --amount 1000.00 --country EG --json",
          "\"route_rule\": \"egypt\"");
      succeeds(app.pkg(), "egypay:routing:validate", "central: ok");
      succeeds(app.pkg(), "egypay:routing:export", "current-route", "listed_then_configured");
    }

    // A rule naming a gateway that doesn't exist fails validation.
    String broken =
        """
        {"version": "1", "rules": [{"id": "x", "kind": "route",
            "then": {"gateways": [{"gateway": "nowhere"}]}}]}""";
    try (App app = newApp(Map.of("EGYPAY_ROUTING_RULES", broken))) {
      app.pkg().egypay().fake("fake");
      Commands.Result result = app.pkg().command("egypay:routing:validate");
      assertNotEquals(0, result.exitCode(), result.output());
      assertTrue(result.output().contains("unknown_gateway"), result.output());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-RULE-012")
  void theRoutingAdminRoutesAreOptInAndGated(Engine engine) {
    String body =
        "{\"amount\": {\"minor\": \"100000\", \"currency\": \"EGP\"}, \"country_signals\":"
            + " {\"explicit\": \"DE\"}}";
    try (Harness h = harness(engine, withTwoRules())) {
      // Off by default.
      Routes.Response off =
          adminRequest(
              h,
              "POST",
              "/egypay/routing/simulate",
              "{\"amount\": {\"minor\": \"100000\", \"currency\": \"EGP\"}}",
              true);
      expectStatus(off.status(), 404, "admin routes off");
    }
    Supplier<Config> on =
        rulesArea(
            Map.of(
                "EGYPAY_ROUTING_RULES", TWO_RULES,
                "EGYPAY_ROUTING_ADMIN_ROUTES", "true",
                "EGYPAY_ROUTING_RULES_TABLE", "true"));
    try (Harness h = harness(engine, on)) {
      rulesFakes(h);
      // On, but no gate: refused.
      expectStatus(
          adminRequest(h, "POST", "/egypay/routing/simulate", body, true).status(), 403, "no gate");

      h.egypay.setRoutingAdminGate(
          (request, ctx) -> request.header("x-admin").equals("yes") ? "ops" : null);
      expectStatus(
          adminRequest(h, "POST", "/egypay/routing/simulate", body, false).status(),
          403,
          "without the header");
      Routes.Response response = adminRequest(h, "POST", "/egypay/routing/simulate", body, true);
      expectStatus(response.status(), 200, "simulate");
      Json.Obj decision = decodeBody(response);
      assertEquals("world", decision.string("route_rule"), response.bodyText());
      assertEquals(
          "intl",
          ((Json.Obj) decision.array("candidates").get(0)).string("gateway"),
          response.bodyText());

      response = adminRequest(h, "GET", "/egypay/routing/rules", "", true);
      expectStatus(response.status(), 200, "rules");
      assertEquals(2, decodeBody(response).array("rules").size());

      // A rule with errors is refused and not stored.
      response =
          adminRequest(
              h,
              "PUT",
              "/egypay/routing/rules/promo",
              "{\"kind\": \"route\", \"then\": {\"gateways\": [{\"gateway\": \"nowhere\"}]}}",
              true);
      expectStatus(response.status(), 422, "a broken rule");
      Json.Arr errs = decodeBody(response).array("errors");
      assertTrue(errs.size() > 0, response.bodyText());
      assertEquals("unknown_gateway", ((Json.Obj) errs.get(0)).string("code"));
      assertEquals(0, h.count(Intents.ROUTING_RULES));

      // A good one is stored, with the gate's actor, and routes from then on.
      String vip =
          """
          {"kind": "route", "priority": "10",
              "when": {"all": [{"attr": "customer.groups", "op": "intersects", "values": ["vip"]}]},
              "then": {"gateways": [{"gateway": "fake"}]}}""";
      response = adminRequest(h, "PUT", "/egypay/routing/rules/vip", vip, true);
      expectStatus(response.status(), 200, "the vip rule: " + response.bodyText());
      List<Row> actors = h.db.table(Intents.ROUTING_RULES).where("rule_id", "vip").get();
      assertEquals(1, actors.size());
      assertEquals("ops", actors.get(0).text("updated_by"));
      Decision chosen =
          h.payments()
              .simulate(
                  Context.newContext(egp(100000)).withCountry("DE").withGroup("vip"), h.context);
      assertEquals("vip", chosen.routeRule);
      expectStatus(
          adminRequest(h, "POST", "/egypay/routing/validate", "", true).status(), 200, "validate");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  void routingAdminStoresReplacesListsValidatesExportsAndDeletesRules(Engine engine) {
    try (Harness h = harness(engine, rulesArea(Map.of("EGYPAY_ROUTING_RULES_TABLE", "true")))) {
      rulesFakes(h);
      Payments payments = h.payments();
      RuleEntry entry =
          RulesJson.parseRuleSet(
                  """
                  {"version": "1", "rules": [{"id": "vip", "kind": "route", "priority": "5",
                      "then": {"gateways": [{"gateway": "fake"}]}}]}""")
              .rules
              .get(0);
      assertTrue(payments.putRoutingRule(entry, null, "ops", h.context).isOk());
      entry.rule.priority = 7;
      assertTrue(payments.putRoutingRule(entry, null, null, h.context).isOk());
      List<Row> rows = h.db.table(Intents.ROUTING_RULES).get();
      assertEquals(1, rows.size());
      assertEquals(7, rows.get(0).longValue("priority"));
      assertEquals(2, rows.get(0).longValue("version"));
      assertNull(rows.get(0).text("updated_by"));
      MergedRules merged = payments.routingRules(h.context);
      List<String> summary = new ArrayList<>();
      for (MergedRule r : merged.rules()) {
        summary.add(r.rule().id + "/" + r.source() + "/" + r.rule().priority);
      }
      assertEquals(List.of("vip/database/7"), summary);
      assertTrue(payments.validateRoutingRules(h.context).isOk());
      RuleSet exported = payments.exportRoutingRules(h.context);
      assertEquals("current-route", exported.rules.get(0).rule.id);
      List<String> gateways = new ArrayList<>();
      exported.rules.get(0).rule.then.gateways.forEach(g -> gateways.add(g.gateway));
      assertEquals(List.of("fake"), gateways);
      assertTrue(payments.deleteRoutingRule("vip", h.context));
      assertFalse(payments.deleteRoutingRule("vip", h.context));
      assertEquals(0, payments.routingRules(h.context).rules().size());
    }
  }
}
