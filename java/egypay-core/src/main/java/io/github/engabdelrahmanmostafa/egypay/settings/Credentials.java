package io.github.engabdelrahmanmostafa.egypay.settings;

import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Mode;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads driver configs from spatie/laravel-settings groups, central and per tenant.
 *
 * <p>Every owner is read on its own: a tenant gets only the rows stored for it, never the central
 * account's secrets, unless {@link #inheritCentral} says so.
 */
public final class Credentials {
  private final Provider provider;
  private final Map<String, CredentialMap> maps = new ConcurrentHashMap<>();
  private volatile Crypt crypt;
  private volatile boolean inheritCentral;
  private volatile boolean unmappedFromConfig = true;

  public Credentials(Provider provider) {
    this.provider = provider;
  }

  /** Read driver config name with m. */
  public Credentials map(String name, CredentialMap m) {
    maps.put(name, m);
    return this;
  }

  /** Decrypt with crypt instead of the application key (APP_KEY). */
  public Credentials withCrypt(Crypt c) {
    this.crypt = c;
    return this;
  }

  /** Use the central rows for a tenant that has none for a driver. Off by default. */
  public Credentials inheritCentral(boolean inherit) {
    this.inheritCentral = inherit;
    return this;
  }

  /**
   * Whether drivers without a map fall back to the base config (default true); otherwise not
   * configured.
   */
  public Credentials unmappedFromConfig(boolean fallback) {
    this.unmappedFromConfig = fallback;
    return this;
  }

  private String decrypt(String group, String property, String payload) {
    Crypt c = crypt != null ? crypt : Crypt.fromEnv();
    String plain;
    try {
      plain = c.decryptString(payload);
    } catch (EgypayException e) {
      throw EgypayException.config("settings `" + group + "." + property + "`: " + e.detail());
    }
    // Crypt::encrypt serializes the value first; Crypt::encryptString doesn't.
    Json value;
    try {
      value = Php.unserialize(plain);
    } catch (EgypayException e) {
      return plain;
    }
    String text = Settings.settingText(value);
    if (text == null) {
      throw EgypayException.config("settings `" + group + "." + property + "` decrypted to null");
    }
    return text;
  }

  private Map<String, Value> rows(Ctx ctx, String owner, CredentialMap m) {
    Map<String, Value> rows = provider.load(ctx, owner, m.group());
    if (rows.isEmpty() && inheritCentral && !owner.equals(Scope.CENTRAL_OWNER)) {
      return provider.load(ctx, Scope.CENTRAL_OWNER, m.group());
    }
    return rows;
  }

  /** The config for gateway name of owner with bare sandbox base configs. */
  public DriverConfig read(Ctx ctx, String owner, String name) {
    return read(ctx, owner, name, new BaseConfigs());
  }

  /**
   * The config for gateway name of owner, read from its settings group. base supplies the
   * configured driver, mode and common options. A name without a map is base's config (or
   * not_configured when unmappedFromConfig is off). Provider errors, a value that doesn't decrypt
   * and an unknown mode are errors.
   */
  public DriverConfig read(Ctx ctx, String owner, String name, Base base) {
    CredentialMap m = maps.get(name);
    if (m == null) {
      if (unmappedFromConfig) {
        return base.driver(name);
      }
      throw EgypayException.notConfigured(name, "a settings map");
    }
    Map<String, Value> rows = rows(ctx, owner, m);
    DriverConfig defaults = base.driver(name);
    String driver = !m.driverName.isEmpty() ? m.driverName : defaults.driver();
    DriverConfig config = new DriverConfig(driver, name).mode(defaults.mode());
    // Availability and display options from the base config stay; credentials don't leak from
    // the environment into a settings-backed owner.
    for (Map.Entry<String, String> e : defaults.options().entrySet()) {
      if (ConfigKeys.COMMON_OPTIONS.contains(e.getKey())) {
        config.option(e.getKey(), e.getValue());
      }
    }
    for (CredentialMap.Field f : m.fields) {
      Value row = rows.get(f.property());
      if (row == null) {
        continue;
      }
      String value = Settings.settingText(row.value());
      if (value == null || value.isEmpty()) {
        continue;
      }
      if (f.kind() == CredentialMap.Kind.ENCRYPTED
          || (f.kind() == CredentialMap.Kind.MAYBE_ENCRYPTED && Settings.looksEncrypted(value))) {
        value = decrypt(m.group(), f.property(), value);
      }
      if (f.kind() == CredentialMap.Kind.OPTION) {
        config.option(f.key(), value);
      } else {
        config.credential(f.key(), value);
      }
    }
    if (!m.modeProperty.isEmpty()) {
      Value row = rows.get(m.modeProperty);
      if (row != null) {
        String mode = Settings.settingText(row.value());
        if (mode != null) {
          config.mode(parseMode(mode, m.group()));
        }
      }
    }
    if (!m.enabledProperty.isEmpty()) {
      Value row = rows.get(m.enabledProperty);
      if (row != null) {
        config.option("enabled", truthy(row.value()) ? "true" : "false");
      }
    }
    return config;
  }

  private static String asciiLower(String s) {
    StringBuilder out = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      out.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
    }
    return out.toString();
  }

  private static Mode parseMode(String value, String group) {
    String v = asciiLower(Settings.trimSpace(value));
    return switch (v) {
      case "live", "production", "prod" -> Mode.LIVE;
      case "test", "sandbox", "staging", "testing" -> Mode.SANDBOX;
      default ->
          throw EgypayException.config("settings group `" + group + "`: unknown mode `" + v + "`");
    };
  }

  private static boolean truthy(Json value) {
    if (value instanceof Json.Bool b) {
      return b.value();
    }
    if (value instanceof Json.Str s) {
      return switch (asciiLower(Settings.trimSpace(s.value()))) {
        case "", "0", "false", "no", "off" -> false;
        default -> true;
      };
    }
    if (value instanceof Json.Num n) {
      Numbers c = Numbers.classify(n.text());
      return c.isInt() && c.integer().signum() != 0;
    }
    return false;
  }
}
