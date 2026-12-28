package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/** A gateway's resolved configuration: the driver, mode, credentials and options. */
public final class DriverConfig implements JsonEncodable {
  private String name;
  private String driver;
  private Mode mode = Mode.SANDBOX;
  private Map<String, Secret> credentials = new LinkedHashMap<>();
  private Map<String, String> options = new LinkedHashMap<>();

  /** A config for a driver, named after it. */
  public DriverConfig(String driver) {
    this(driver, driver);
  }

  /** A config for a driver under a gateway name. */
  public DriverConfig(String driver, String name) {
    this.driver = driver;
    this.name = name;
  }

  public DriverConfig copy() {
    DriverConfig out = new DriverConfig(driver, name);
    out.mode = mode;
    out.credentials = new LinkedHashMap<>(credentials);
    out.options = new LinkedHashMap<>(options);
    return out;
  }

  /** The gateway name. */
  public String name() {
    return name;
  }

  public DriverConfig name(String v) {
    name = v;
    return this;
  }

  /** The driver this gateway runs on. */
  public String driver() {
    return driver;
  }

  public DriverConfig driver(String v) {
    driver = v;
    return this;
  }

  public Mode mode() {
    return mode;
  }

  public DriverConfig mode(Mode v) {
    mode = v;
    return this;
  }

  public Map<String, Secret> credentials() {
    return credentials;
  }

  public Map<String, String> options() {
    return options;
  }

  public DriverConfig credential(String key, String value) {
    credentials.put(key, new Secret(value));
    return this;
  }

  public DriverConfig option(String key, String value) {
    options.put(key, value);
    return this;
  }

  /** A credential, or not_configured when missing or blank. */
  public String secret(String key) {
    String v = secretOrNull(key);
    if (v == null) {
      throw EgypayException.notConfigured(name, key);
    }
    return v;
  }

  /** A credential, or null when missing or blank. */
  public String secretOrNull(String key) {
    Secret s = credentials.get(key);
    return s != null && !s.isEmpty() ? s.expose() : null;
  }

  /** An option, or not_configured. */
  public String require(String key) {
    String v = get(key);
    if (v == null) {
      throw EgypayException.notConfigured(name, key);
    }
    return v;
  }

  /** An option, trimmed; null when missing or blank. */
  public String get(String key) {
    String v = options.get(key);
    if (v == null) {
      return null;
    }
    String t = v.trim();
    return t.isEmpty() ? null : t;
  }

  public String getOr(String key, String fallback) {
    String v = get(key);
    return v != null ? v : fallback;
  }

  /** The base URL: the {@code base_url} option, else the mode's, without a trailing slash. */
  public String baseUrl(String sandbox, String live) {
    String base = get("base_url");
    if (base == null) {
      base = mode == Mode.LIVE ? live : sandbox;
    }
    return base.replaceAll("/+$", "");
  }

  public boolean isEnabled() {
    String v = get("enabled");
    if (v == null) {
      return true;
    }
    return !List.of("false", "0", "no", "off").contains(v.toLowerCase(Locale.ROOT));
  }

  /** The {@code methods} option as lower-case names; null when not set. */
  public List<String> methods() {
    return csv(get("methods"));
  }

  /** The {@code currencies} option, upper case; null when not set. */
  public List<String> currencies() {
    List<String> out = csv(get("currencies"));
    if (out == null) {
      return null;
    }
    out.replaceAll(c -> c.toUpperCase(Locale.ROOT));
    return out;
  }

  private Long intOption(String key) {
    String v = get(key);
    if (v == null || !v.matches("[+-]?\\d+")) {
      return null;
    }
    BigInteger n = new BigInteger(v.startsWith("+") ? v.substring(1) : v);
    if (n.bitLength() > 63) {
      return null;
    }
    return n.longValue();
  }

  public Long minMinor() {
    return intOption("min_minor");
  }

  public Long maxMinor() {
    return intOption("max_minor");
  }

  public AmountPolicy amountPolicy() {
    String v = get("amount_policy");
    AmountPolicy p = v != null ? AmountPolicy.parse(v) : null;
    return p != null ? p : AmountPolicy.EXACT;
  }

  public String label() {
    return getOr("label", name);
  }

  public String logo() {
    return getOr("logo", driver);
  }

  /** Every non-empty credential value (to redact). */
  public List<String> secretValues() {
    List<String> out = new ArrayList<>();
    for (Secret s : credentials.values()) {
      if (!s.expose().isEmpty()) {
        out.add(s.expose());
      }
    }
    return out;
  }

  /** Read EGYPAY_&lt;NAME&gt;_&lt;KEY&gt; variables for these keys, the mode and the driver. */
  public DriverConfig readEnv(
      Function<String, String> env, List<String> secrets, List<String> optionKeys) {
    String prefix = "EGYPAY_" + envName(name) + "_";
    for (String key : secrets) {
      String v = env.apply(prefix + key.toUpperCase(Locale.ROOT));
      if (v != null) {
        credential(key, v);
      }
    }
    for (String key : optionKeys) {
      String v = env.apply(prefix + key.toUpperCase(Locale.ROOT));
      if (v != null) {
        option(key, v);
      }
    }
    String m = env.apply(prefix + "MODE");
    if (m != null) {
      try {
        mode = Mode.parse(m);
      } catch (EgypayException e) {
        // an unknown mode keeps the current one
      }
    }
    String d = env.apply(prefix + "DRIVER");
    if (d != null) {
      driver = d;
    }
    return this;
  }

  /** A JSON form with every secret redacted. */
  @Override
  public Json toJson() {
    Json.Obj creds = Json.obj();
    for (String k : credentials.keySet()) {
      creds.put(k, Secret.REDACTED);
    }
    return Json.obj(
        "name", name, "driver", driver, "mode", mode, "credentials", creds, "options", options);
  }

  @Override
  public String toString() {
    return toJson().toString();
  }

  private static List<String> csv(String value) {
    if (value == null) {
      return null;
    }
    List<String> out = new ArrayList<>();
    for (String part : value.split(",")) {
      String p = part.trim().toLowerCase(Locale.ROOT);
      if (!p.isEmpty()) {
        out.add(p);
      }
    }
    return out;
  }

  /**
   * A gateway name's environment segment: upper-case letters and digits, anything else {@code _}.
   */
  public static String envName(String name) {
    StringBuilder out = new StringBuilder();
    name.codePoints()
        .forEach(
            ch -> {
              if (ch >= 'a' && ch <= 'z') {
                out.append((char) (ch - 32));
              } else if ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) {
                out.append((char) ch);
              } else {
                out.append('_');
              }
            });
    return out.toString();
  }

  /** A comma-separated list, trimmed, blanks dropped. */
  public static List<String> list(String value) {
    List<String> out = new ArrayList<>();
    for (String p : value.split(",")) {
      String t = p.trim();
      if (!t.isEmpty()) {
        out.add(t);
      }
    }
    return out;
  }
}
