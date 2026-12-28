package io.github.engabdelrahmanmostafa.egypay.routing;

import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.asciiEqualFold;
import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.asciiLower;
import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.asciiUpper;
import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.sortedSet;
import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.trimSpace;

import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What rules are evaluated against: the RoutingContext an application builds for a checkout, and
 * the customer's country resolved from CountrySignals.
 *
 * <p>egypay never reads request headers on its own: the application passes what it knows. An IP
 * country header is only worth something behind the edge that sets it, and only when the origin
 * accepts traffic from that edge alone (countrySignalsFromHeaders).
 */
public final class Context {
  private Context() {}

  /** The signals a customer's country is resolved from (null: not known). */
  public record CountrySignals(String explicit, String billing, String ip, String phone) {
    /** The signals with another explicit country. */
    public CountrySignals withExplicit(String country) {
      return new CountrySignals(country, billing, ip, phone);
    }
  }

  /** No signals. */
  public static CountrySignals emptyCountrySignals() {
    return new CountrySignals(null, null, null, null);
  }

  /** An edge (CDN) that sets a country header. */
  public enum TrustedEdge {
    /** Sets CF-IPCountry. */
    CLOUDFLARE,
    /** Sets X-Vercel-IP-Country. */
    VERCEL,
    /** Sets CloudFront-Viewer-Country. */
    CLOUDFRONT
  }

  /** The header the edge sets (lower case). */
  public static String trustedEdgeHeader(TrustedEdge e) {
    return switch (e) {
      case VERCEL -> "x-vercel-ip-country";
      case CLOUDFRONT -> "cloudfront-viewer-country";
      case CLOUDFLARE -> "cf-ipcountry";
    };
  }

  /**
   * Reads the IP country from the one header edge sets. Call it only when the application runs
   * behind that edge and its origin accepts traffic from the edge alone: anyone reaching the origin
   * directly can send the header. headers are (name, value) pairs.
   */
  public static CountrySignals countrySignalsFromHeaders(
      List<Map.Entry<String, String>> headers, TrustedEdge edge) {
    String wanted = trustedEdgeHeader(edge);
    for (Map.Entry<String, String> h : headers) {
      if (asciiEqualFold(h.getKey(), wanted)) {
        return new CountrySignals(null, null, h.getValue(), null);
      }
    }
    return emptyCountrySignals();
  }

  /** Which signal decided customer.country. */
  public enum CountrySource {
    EXPLICIT("explicit"),
    BILLING("billing"),
    PHONE("phone"),
    IP("ip");

    private final String wire;

    CountrySource(String wire) {
      this.wire = wire;
    }

    /** The wire name. */
    public String wire() {
      return wire;
    }
  }

  /** Parses a wire name; null when unknown. */
  public static CountrySource parseCountrySource(String text) {
    for (CountrySource s : CountrySource.values()) {
      if (s.wire.equals(text)) {
        return s;
      }
    }
    return null;
  }

  /** The default precedence: explicit, billing, phone, IP. */
  public static final List<CountrySource> DEFAULT_PRECEDENCE =
      List.of(CountrySource.EXPLICIT, CountrySource.BILLING, CountrySource.PHONE, CountrySource.IP);

  /** The resolved country and where it came from; signals are kept as country codes only. */
  public static final class CountryResolution {
    /** customer.country, when any signal was well-formed. */
    public String value;

    /** The signal it came from. */
    public CountrySource source;

    /** Each signal by wire name, normalised (null when missing or malformed). */
    public Map<String, String> signals = new LinkedHashMap<>();

    /** The IP signal was T1 (Tor). */
    public boolean ipAnonymous;

    /** The JSON form: {"value", "source", "signals", "ip_anonymous"}. */
    public Json.Obj toJson() {
      Json.Obj sig = Json.obj();
      signals.forEach(sig::put);
      return Json.obj(
          "value", value,
          "source", source == null ? null : source.wire(),
          "signals", sig,
          "ip_anonymous", ipAnonymous);
    }
  }

  /** An ISO 3166-1 alpha-2 code, upper-cased, or null when malformed or XX. */
  public static String normalizeCountry(String text) {
    String code = asciiUpper(trimSpace(text));
    if (code.length() != 2
        || code.charAt(0) < 'A'
        || code.charAt(0) > 'Z'
        || code.charAt(1) < 'A'
        || code.charAt(1) > 'Z'
        || code.equals("XX")) {
      return null;
    }
    return code;
  }

  /**
   * The country of an E.164 number for calling codes that name one country (+1 is shared, so it is
   * never derived). A two-letter code is taken as it is.
   */
  public static String phoneCountry(String phone) {
    String trimmed = trimSpace(phone);
    if (Ascii.byteLength(trimmed) == 2) {
      return normalizeCountry(trimmed);
    }
    String rest;
    if (trimmed.startsWith("+")) {
      rest = trimmed.substring(1);
    } else if (trimmed.startsWith("00")) {
      rest = trimmed.substring(2);
    } else {
      return null;
    }
    StringBuilder d = new StringBuilder();
    for (int i = 0; i < rest.length(); i++) {
      char c = rest.charAt(i);
      if (c >= '0' && c <= '9') {
        d.append(c);
      }
    }
    if (d.length() < 7) {
      return null;
    }
    // Longest prefix first: three-digit codes, then two, then one.
    for (int length : new int[] {3, 2, 1}) {
      String prefix = d.substring(0, length);
      for (String[] cc : CALLING_CODES) {
        if (cc[0].equals(prefix)) {
          return cc[1];
        }
      }
    }
    return null;
  }

  /** Calling codes that belong to one country (ITU-T E.164 assignments). */
  private static final String[][] CALLING_CODES = {
    {"20", "EG"}, {"212", "MA"}, {"213", "DZ"}, {"216", "TN"}, {"218", "LY"}, {"249", "SD"},
    {"27", "ZA"}, {"30", "GR"}, {"31", "NL"}, {"32", "BE"}, {"33", "FR"}, {"34", "ES"},
    {"36", "HU"}, {"39", "IT"}, {"40", "RO"}, {"41", "CH"}, {"43", "AT"}, {"44", "GB"},
    {"45", "DK"}, {"46", "SE"}, {"47", "NO"}, {"48", "PL"}, {"49", "DE"}, {"52", "MX"},
    {"55", "BR"}, {"60", "MY"}, {"61", "AU"}, {"62", "ID"}, {"63", "PH"}, {"64", "NZ"},
    {"65", "SG"}, {"66", "TH"}, {"81", "JP"}, {"82", "KR"}, {"84", "VN"}, {"86", "CN"},
    {"90", "TR"}, {"91", "IN"}, {"92", "PK"}, {"234", "NG"}, {"254", "KE"}, {"351", "PT"},
    {"353", "IE"}, {"358", "FI"}, {"961", "LB"}, {"962", "JO"}, {"963", "SY"}, {"964", "IQ"},
    {"965", "KW"}, {"966", "SA"}, {"967", "YE"}, {"968", "OM"}, {"970", "PS"}, {"971", "AE"},
    {"973", "BH"}, {"974", "QA"},
  };

  /** Resolves customer.country: the first well-formed signal in precedence wins. */
  public static CountryResolution resolveCountry(
      CountrySignals signals, List<CountrySource> precedence) {
    String ipRaw = signals.ip() != null ? asciiUpper(trimSpace(signals.ip())) : null;
    CountryResolution resolution = new CountryResolution();
    resolution.ipAnonymous = "T1".equals(ipRaw);
    Map<CountrySource, String> values = new EnumMap<>(CountrySource.class);
    if (ipRaw != null && !ipRaw.equals("T1")) {
      values.put(CountrySource.IP, normalizeCountry(ipRaw));
    }
    if (signals.explicit() != null) {
      values.put(CountrySource.EXPLICIT, normalizeCountry(signals.explicit()));
    }
    if (signals.billing() != null) {
      values.put(CountrySource.BILLING, normalizeCountry(signals.billing()));
    }
    if (signals.phone() != null) {
      values.put(CountrySource.PHONE, phoneCountry(signals.phone()));
    }
    for (CountrySource source : DEFAULT_PRECEDENCE) {
      resolution.signals.put(source.wire(), values.get(source));
    }
    for (CountrySource source : precedence) {
      String v = values.get(source);
      if (v != null) {
        resolution.value = v;
        resolution.source = source;
        break;
      }
    }
    return resolution;
  }

  /** Everything a rule can test about a checkout. */
  public static final class RoutingContext {
    /** The base amount (the intent's). */
    public Money amount;

    /** The requested method kinds (empty: any). */
    public List<String> methods = new ArrayList<>();

    public CountrySignals countrySignals = emptyCountrySignals();

    /** The signal precedence (null: explicit, billing, phone, IP). */
    public List<CountrySource> countryPrecedence;

    /** customer.id. */
    public String customerId;

    /** customer.groups (a set: sorted, unique). */
    public List<String> groups = new ArrayList<>();

    /** customer.returning. */
    public Boolean returning;

    /** The owner key ("" = central); filled by egypay. */
    public String scope;

    /** tenant.id, tenant.plan, tenant.type. */
    public Map<String, String> tenant = new LinkedHashMap<>();

    /** web, mobile, pos, api, admin, …. */
    public String channel;

    /** course, subscription, top_up, …. */
    public String purpose;

    public Boolean onBehalfOf;

    /** metadata.&lt;key&gt; (string values only). */
    public Map<String, String> metadata = new LinkedHashMap<>();

    public RoutingContext(Money amount) {
      this.amount = amount;
    }

    /** Sets the country signals. */
    public RoutingContext withCountrySignals(CountrySignals signals) {
      this.countrySignals = signals;
      return this;
    }

    /** Sets the explicit country. */
    public RoutingContext withCountry(String country) {
      this.countrySignals = countrySignals.withExplicit(country);
      return this;
    }

    /** Sets the signal precedence. */
    public RoutingContext withCountryPrecedence(CountrySource... precedence) {
      this.countryPrecedence = new ArrayList<>(Arrays.asList(precedence));
      return this;
    }

    /** Adds a customer group. */
    public RoutingContext withGroup(String group) {
      List<String> all = new ArrayList<>(groups);
      all.add(group);
      this.groups = sortedSet(all);
      return this;
    }

    /** Sets customer.returning. */
    public RoutingContext withReturning(boolean returning) {
      this.returning = returning;
      return this;
    }

    /** Sets channel. */
    public RoutingContext withChannel(String channel) {
      this.channel = channel;
      return this;
    }

    /** Sets purpose. */
    public RoutingContext withPurpose(String purpose) {
      this.purpose = purpose;
      return this;
    }

    /** Sets the requested method kinds. */
    public RoutingContext withMethods(String... methods) {
      this.methods = new ArrayList<>(Arrays.asList(methods));
      return this;
    }

    /**
     * Sets a free attribute: tenant.plan, tenant.type, tenant.id, customer.id, channel, purpose or
     * metadata.&lt;key&gt;.
     */
    public RoutingContext withAttribute(String name, String value) {
      if (name.startsWith("tenant.")) {
        tenant.put(name.substring("tenant.".length()), value);
      } else if (name.startsWith("metadata.")) {
        metadata.put(name.substring("metadata.".length()), value);
      } else {
        switch (name) {
          case "customer.id" -> customerId = value;
          case "channel" -> channel = value;
          case "purpose" -> purpose = value;
          default -> {}
        }
      }
      return this;
    }

    /** The context's resolved country. */
    public CountryResolution resolveCountry() {
      return contextResolveCountry(this);
    }
  }

  /** A context for a base amount. */
  public static RoutingContext newContext(Money amount) {
    return new RoutingContext(amount);
  }

  /**
   * The context a checkout request implies: its amount, methods, customer id and country (as the
   * explicit signal), on-behalf-of and string metadata.
   */
  public static RoutingContext contextFromRequest(CheckoutRequest request) {
    RoutingContext c = newContext(request.amount());
    for (Method method : request.methods()) {
      c.methods.add(method.type());
    }
    var customer = request.customer();
    if (customer != null) {
      if (customer.id() != null && !customer.id().isEmpty()) {
        c.customerId = customer.id();
      }
      if (customer.country() != null && !customer.country().isEmpty()) {
        c.countrySignals = c.countrySignals.withExplicit(customer.country());
      }
    }
    if (request.onBehalfOf() != null) {
      c.onBehalfOf = !request.onBehalfOf().isEmpty();
    }
    c.metadata = stringMetadata(request.metadata());
    return c;
  }

  /** The string values of request metadata (others are absent to rules). */
  public static Map<String, String> stringMetadata(Map<String, ?> metadata) {
    Map<String, String> out = new LinkedHashMap<>();
    if (metadata == null) {
      return out;
    }
    for (Map.Entry<String, ?> e : metadata.entrySet()) {
      Object v = e.getValue();
      if (v instanceof String s) {
        out.put(e.getKey(), s);
      } else if (v instanceof Json.Str s) {
        out.put(e.getKey(), s.value());
      }
    }
    return out;
  }

  /** The string values of a JSON object. */
  public static Map<String, String> stringMetadata(Json.Obj metadata) {
    return stringMetadata(metadata == null ? null : metadata.fields());
  }

  private static List<String> strs(Json v) {
    List<String> out = new ArrayList<>();
    if (v instanceof Json.Arr a) {
      for (Json item : a) {
        if (item instanceof Json.Str s) {
          out.add(s.value());
        }
      }
    }
    return out;
  }

  private static String text(Json v) {
    return v instanceof Json.Str s ? s.value() : null;
  }

  private static Boolean bool(Json v) {
    return v instanceof Json.Bool b ? b.value() : null;
  }

  private static Json field(Json m, String key) {
    return m instanceof Json.Obj o ? o.get(key) : null;
  }

  /**
   * Parses the language-neutral context document (spec/schemas/routing-context.schema.json: amounts
   * as {"minor": "100000", "currency": "EGP"}, customer, tenant, metadata); invalid_request when it
   * doesn't match the schema.
   */
  public static RoutingContext contextFromSpec(Json value) {
    if (!(value instanceof Json.Obj object)) {
      throw invalid("not an object");
    }
    if (!object.has("amount")) {
      throw invalid("`amount` is required");
    }
    Json amount = object.get("amount");
    Json rawMinor = field(amount, "minor");
    Long minor;
    if (rawMinor instanceof Json.Str s) {
      minor = Ascii.parseInt64(s.value());
      if (minor == null) {
        throw invalid("bad `amount.minor`");
      }
    } else if (rawMinor instanceof Json.Num n) {
      minor = Ascii.parseInt64(n.text());
      if (minor == null) {
        throw invalid("bad `amount.minor`");
      }
    } else {
      throw invalid("`amount.minor` is required");
    }
    if (!(field(amount, "currency") instanceof Json.Str code)) {
      throw invalid("`amount.currency` is required");
    }
    RoutingContext c = newContext(new Money(minor, Money.parseCurrency(code.value())));
    c.methods = strs(object.get("methods"));
    if (object.has("country_signals")) {
      Json signals = object.get("country_signals");
      c.countrySignals =
          new CountrySignals(
              text(field(signals, "explicit")),
              text(field(signals, "billing")),
              text(field(signals, "ip")),
              text(field(signals, "phone")));
    }
    if (object.has("country_precedence")) {
      List<CountrySource> list = new ArrayList<>();
      for (String name : strs(object.get("country_precedence"))) {
        CountrySource source = parseCountrySource(name);
        if (source == null) {
          throw invalid("unknown country signal `" + name + "`");
        }
        list.add(source);
      }
      c.countryPrecedence = list;
    }
    if (object.has("customer")) {
      Json customer = object.get("customer");
      c.customerId = text(field(customer, "id"));
      c.groups = sortedSet(strs(field(customer, "groups")));
      c.returning = bool(field(customer, "returning"));
    }
    c.scope = text(object.get("scope"));
    if (object.get("tenant") instanceof Json.Obj tenant) {
      c.tenant = stringMetadata(tenant);
    }
    c.channel = text(object.get("channel"));
    c.purpose = text(object.get("purpose"));
    c.onBehalfOf = bool(object.get("on_behalf_of"));
    if (object.get("metadata") instanceof Json.Obj metadata) {
      c.metadata = stringMetadata(metadata);
    }
    return c;
  }

  private static EgypayException invalid(String what) {
    return EgypayException.invalidRequest("routing context: " + what);
  }

  /** The context's resolved country. */
  public static CountryResolution contextResolveCountry(RoutingContext c) {
    return resolveCountry(
        c.countrySignals, c.countryPrecedence != null ? c.countryPrecedence : DEFAULT_PRECEDENCE);
  }

  /** A normalised attribute value. */
  public sealed interface AttrValue {
    /** A string. */
    record Text(String text) implements AttrValue {}

    /** A boolean. */
    record Flag(boolean flag) implements AttrValue {}

    /** A set of strings (sorted, unique). */
    record Set(List<String> set) implements AttrValue {}

    /** An amount. */
    record Amount(Money money) implements AttrValue {}
  }

  private static AttrValue textValue(String s) {
    return s == null ? null : new AttrValue.Text(s);
  }

  private static AttrValue boolValue(Boolean b) {
    return b == null ? null : new AttrValue.Flag(b);
  }

  private static AttrValue lower(String s) {
    return s == null || s.isEmpty() ? null : new AttrValue.Text(asciiLower(trimSpace(s)));
  }

  /**
   * The attribute's value, normalised for comparison (country and currency codes upper-cased;
   * methods, channel and purpose lower-cased; everything else exact). null = missing.
   */
  public static AttrValue contextValue(
      RoutingContext c, String attribute, CountryResolution country) {
    switch (attribute) {
      case "customer.country" -> {
        return textValue(country.value);
      }
      case "billing.country" -> {
        return textValue(country.signals.get("billing"));
      }
      case "ip.country" -> {
        return textValue(country.signals.get("ip"));
      }
      case "phone.country" -> {
        return textValue(country.signals.get("phone"));
      }
      case "ip.anonymous" -> {
        return new AttrValue.Flag(country.ipAnonymous);
      }
      case "customer.id" -> {
        return textValue(c.customerId);
      }
      case "customer.groups" -> {
        return c.groups.isEmpty() ? null : new AttrValue.Set(sortedSet(c.groups));
      }
      case "customer.returning" -> {
        return boolValue(c.returning);
      }
      case "currency" -> {
        return new AttrValue.Text(c.amount.currency());
      }
      case "amount" -> {
        return new AttrValue.Amount(c.amount);
      }
      case "methods" -> {
        List<String> set = new ArrayList<>();
        for (String raw : c.methods) {
          String m = asciiLower(trimSpace(raw));
          if (!m.isEmpty()) {
            set.add(m);
          }
        }
        return set.isEmpty() ? null : new AttrValue.Set(sortedSet(set));
      }
      case "scope" -> {
        return textValue(c.scope);
      }
      case "tenant.id", "tenant.plan", "tenant.type" -> {
        String key = attribute.substring("tenant.".length());
        return c.tenant.containsKey(key) ? new AttrValue.Text(c.tenant.get(key)) : null;
      }
      case "channel" -> {
        return lower(c.channel);
      }
      case "purpose" -> {
        return lower(c.purpose);
      }
      case "on_behalf_of" -> {
        return boolValue(c.onBehalfOf);
      }
      default -> {
        if (attribute.startsWith("metadata.")) {
          String key = attribute.substring("metadata.".length());
          if (c.metadata.containsKey(key)) {
            return new AttrValue.Text(c.metadata.get(key));
          }
        }
        return null;
      }
    }
  }

  /**
   * The context as stored on an intent: the customer id, metadata and raw signals are dropped (the
   * trace keeps only the attribute names conditions referenced and country codes).
   */
  public static Json.Obj contextRedacted(RoutingContext c) {
    CountryResolution country = contextResolveCountry(c);
    Json.Obj out =
        Json.obj(
            "amount",
            Json.obj("minor", Json.num(c.amount.minor()), "currency", c.amount.currency()),
            "currency",
            c.amount.currency());
    if (country.value != null) {
      out.put("customer.country", country.value);
    }
    if (!c.methods.isEmpty()) {
      out.put("methods", new ArrayList<>(c.methods));
    }
    if (!c.groups.isEmpty()) {
      out.put("customer.groups", sortedSet(c.groups));
    }
    out.putIfNotNull("channel", c.channel);
    out.putIfNotNull("purpose", c.purpose);
    c.tenant.forEach((k, v) -> out.put("tenant." + k, v));
    return out;
  }

  /** The attributes a rule may name (metadata.&lt;key&gt; aside). */
  public static final List<String> ATTRIBUTES =
      List.of(
          "customer.country",
          "customer.id",
          "customer.groups",
          "customer.returning",
          "billing.country",
          "ip.country",
          "ip.anonymous",
          "phone.country",
          "currency",
          "amount",
          "methods",
          "scope",
          "tenant.id",
          "tenant.plan",
          "tenant.type",
          "channel",
          "purpose",
          "on_behalf_of",
          "now");

  /** Attributes known only after the provider reports them: never routing inputs. */
  public static final List<String> POST_HOC_ATTRIBUTES =
      List.of("card.bin_country", "payer.country");

  /** Whether attribute is in the vocabulary. */
  public static boolean isAttribute(String attribute) {
    if (ATTRIBUTES.contains(attribute)) {
      return true;
    }
    if (!attribute.startsWith("metadata.")) {
      return false;
    }
    String key = attribute.substring("metadata.".length());
    if (key.isEmpty() || key.length() > 64) {
      return false;
    }
    for (int i = 0; i < key.length(); i++) {
      char ch = key.charAt(i);
      boolean ok =
          (ch >= 'A' && ch <= 'Z')
              || (ch >= 'a' && ch <= 'z')
              || (ch >= '0' && ch <= '9')
              || ch == '_'
              || ch == '.'
              || ch == '-';
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  /** Country attributes' operands are upper-cased country codes. */
  public static boolean isCountryAttribute(String attribute) {
    return switch (attribute) {
      case "customer.country", "billing.country", "ip.country", "phone.country" -> true;
      default -> false;
    };
  }

  /** Attributes compared lower-cased. */
  public static boolean isLowercaseAttribute(String attribute) {
    return attribute.equals("methods")
        || attribute.equals("channel")
        || attribute.equals("purpose");
  }

  /** Attributes whose actual value the trace never records. */
  public static boolean isRedactedAttribute(String attribute) {
    return attribute.equals("customer.id") || attribute.startsWith("metadata.");
  }
}
