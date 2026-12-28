package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.Config;
import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.EgypaySettings;
import io.github.engabdelrahmanmostafa.egypay.SettingsSources.CachedSettings;
import io.github.engabdelrahmanmostafa.egypay.SettingsSources.EnvSettings;
import io.github.engabdelrahmanmostafa.egypay.StaticTenants;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import io.github.engabdelrahmanmostafa.egypay.settings.MemoryProvider;
import io.github.engabdelrahmanmostafa.egypay.settings.Provider;
import io.github.engabdelrahmanmostafa.egypay.settings.Value;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Port of node test/scenarios/settings_sources.test.ts. */
class SettingsSourcesTest {
  private static final Ctx CTX = Ctx.BACKGROUND;

  @Test
  void envSettingsReadCentralLockedAndTenantValues() {
    Map<String, String> vars = new LinkedHashMap<>();
    vars.put("EGYPAY__CURRENCY", "SAR");
    vars.put("EGYPAY__LOCKED__MODE", "live");
    vars.put("EGYPAY__MODE", "sandbox");
    vars.put("EGYPAY__ROUTE", "[\"paymob\",\"kashier\"]");
    vars.put("EGYPAY__TENANT_ACME__FEE", "15");
    vars.put("EGYPAY_DEFAULT", "paymob");
    vars.put("OTHER__CURRENCY", "USD");
    EnvSettings env = new EnvSettings(vars);
    Map<String, Value> central = env.load(CTX, Scope.CENTRAL_OWNER, "egypay");
    assertEquals(new Value(Json.str("SAR"), false), central.get("currency"));
    assertEquals(
        new Value(Json.str("live"), true),
        central.get("mode"),
        "a locked value wins over the plain one");
    Json route = central.get("route").value();
    assertTrue(route instanceof Json.Arr a && a.size() == 2, "JSON values are parsed");
    assertFalse(
        central.containsKey("tenant_acme__fee"), "tenant values stay out of central values");
    assertEquals(3, central.size(), "configuration variables stay out of central values");
    Map<String, Value> acme = env.load(CTX, "acme", "egypay");
    assertEquals(1, acme.size());
    assertEquals("15", JsonText.valueText(acme.get("fee").value()));
  }

  @Test
  void tenantDataIsTheDefaultSettingsProviderUnderTenancy() {
    Egypay e = new Egypay(Config.defaults());
    assertEquals(0, e.settingsProviders().size(), "without tenancy there is no default provider");
    e.setTenancy(new StaticTenants().put("acme", Json.obj("default", "kashier")));
    List<Provider> providers = e.settingsProviders();
    assertEquals(1, providers.size());
    Map<String, Value> values = providers.get(0).load(CTX, "acme", EgypaySettings.GROUP);
    assertEquals(Json.str("kashier"), values.get("default").value());
    assertEquals(
        0,
        providers.get(0).load(CTX, Scope.CENTRAL_OWNER, EgypaySettings.GROUP).size(),
        "central lookups get nothing");
    assertEquals(
        0,
        providers.get(0).load(CTX, "nobody", EgypaySettings.GROUP).size(),
        "an unknown tenant has nothing");
    assertEquals(0, providers.get(0).load(CTX, "acme", "shop").size(), "other groups get nothing");
    e.setSettingsProviders(new MemoryProvider());
    assertEquals(1, e.settingsProviders().size());
    assertInstanceOf(
        MemoryProvider.class,
        e.settingsProviders().get(0),
        "registered providers replace the default");
  }

  @Test
  void cachedSettingsReuseAnswersUntilForgotten() throws InterruptedException {
    AtomicInteger loads = new AtomicInteger();
    Provider inner =
        (ctx, owner, group) -> {
          loads.incrementAndGet();
          return Map.of("mode", new Value(Json.str("live"), false));
        };
    CachedSettings cached = new CachedSettings(inner);
    for (int i = 0; i < 3; i++) {
      Map<String, Value> v = cached.load(CTX, "acme", "egypay");
      assertEquals(Json.str("live"), v.get("mode").value());
    }
    assertEquals(1, loads.get());
    cached.load(CTX, Scope.CENTRAL_OWNER, "egypay");
    cached.forget("acme");
    cached.load(CTX, "acme", "egypay");
    cached.load(CTX, Scope.CENTRAL_OWNER, "egypay");
    assertEquals(3, loads.get(), "forgetting one owner keeps the others");
    cached.ttl(1);
    Thread.sleep(5);
    cached.load(CTX, Scope.CENTRAL_OWNER, "egypay");
    assertEquals(4, loads.get(), "an expired answer is reloaded");
    cached.forgetAll();
  }
}
