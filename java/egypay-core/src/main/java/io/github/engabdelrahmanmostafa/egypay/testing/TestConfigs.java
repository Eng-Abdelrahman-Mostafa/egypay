package io.github.engabdelrahmanmostafa.egypay.testing;

import io.github.engabdelrahmanmostafa.egypay.drivers.Drivers;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Test configurations for the built-in drivers, and webhook signing for tests. */
public final class TestConfigs {
  private TestConfigs() {}

  /** A test config for a built-in driver with placeholder credentials. */
  public static DriverConfig testConfig(String driver) {
    DriverConfig config = new DriverConfig(driver);
    ConfigKeys keys = Drivers.configKeys(driver);
    for (String key : keys.secrets()) {
      String value = "test-" + key;
      if (driver.equals("paysky")) {
        value = "74657374";
      } else if (driver.equals("fake") && key.equals("secret")) {
        value = FakeGateway.TEST_SECRET;
      } else if (driver.equals("stripe") && key.equals("secret_key")) {
        value = "sk_test_egypay";
      } else if (driver.equals("stripe") && key.equals("webhook_secret")) {
        value = "whsec_test_secret";
      }
      config.credential(key, value);
    }
    if (driver.equals("paypal")) {
      config.option("webhook_id", "1JE4291016473214C");
    }
    for (String key : keys.required()) {
      if (config.get(key) != null || config.secretOrNull(key) != null) {
        continue;
      }
      config.option(key, "test-" + key);
    }
    return config;
  }

  /** The environment that configures driver like {@link #testConfig} plus options. */
  public static Map<String, String> testEnv(String driver, Map<String, String> options) {
    DriverConfig config = testConfig(driver);
    ConfigKeys keys = Drivers.configKeys(driver);
    String prefix = "EGYPAY_" + DriverConfig.envName(driver) + "_";
    Map<String, String> env = new LinkedHashMap<>();
    List<String> all = new ArrayList<>(keys.secrets());
    all.addAll(keys.options());
    for (String key : all) {
      String secret = config.secretOrNull(key);
      if (secret != null) {
        env.put(prefix + key.toUpperCase(Locale.ROOT), secret);
      } else {
        String value = config.get(key);
        if (value != null) {
          env.put(prefix + key.toUpperCase(Locale.ROOT), value);
        }
      }
    }
    if (options != null) {
      for (Map.Entry<String, String> e : options.entrySet()) {
        env.put(prefix + e.getKey().toUpperCase(Locale.ROOT), e.getValue());
      }
    }
    return env;
  }

  /**
   * Sign payload (the provider's own webhook body) the way the config's driver signs webhooks.
   * Only the fake driver is signed here so far; the other drivers' signing helpers join it as the
   * drivers are ported.
   */
  public static IncomingRequest signedWebhook(DriverConfig config, Object payload) {
    if (config.driver().equals("fake")) {
      return FakeGateway.webhook(config.secret("secret"), payload);
    }
    throw EgypayException.config(
        "no webhook signing helper for driver `" + config.driver() + "`");
  }
}
