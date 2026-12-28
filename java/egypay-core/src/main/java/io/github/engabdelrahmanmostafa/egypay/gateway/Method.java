package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;
import java.util.List;

/**
 * A payment method: a tagged value. Wallets and BNPL carry a provider, kiosks a network, {@code
 * other} a free value. Only the field the type carries is set (the others are null).
 */
public record Method(String type, String provider, String network, String value)
    implements JsonEncodable {

  public static final List<String> KINDS =
      List.of(
          "card",
          "wallet",
          "fawry_reference",
          "kiosk",
          "bnpl",
          "bank_installments",
          "meeza",
          "apple_pay",
          "instapay",
          "paypal",
          "google_pay",
          "link",
          "other");
  public static final List<String> WALLET_PROVIDERS =
      List.of("vodafone_cash", "orange_cash", "etisalat_cash", "we_pay", "any");
  public static final List<String> KIOSK_NETWORKS = List.of("aman", "masary", "any");
  public static final List<String> BNPL_PROVIDERS =
      List.of("valu", "souhoola", "shahry", "sympl", "halan", "contact", "any");

  public static final Method CARD = new Method("card", null, null, null);

  /** A method without a payload ({@code card}, {@code meeza}, {@code apple_pay}...). */
  public static Method simple(String kind) {
    return new Method(kind, null, null, null);
  }

  public static Method wallet(String provider) {
    return new Method("wallet", provider, null, null);
  }

  public static Method kiosk(String network) {
    return new Method("kiosk", null, network, null);
  }

  public static Method bnpl(String provider) {
    return new Method("bnpl", provider, null, null);
  }

  public static Method other(String value) {
    return new Method("other", null, null, value);
  }

  /** A Fawry reference code or a kiosk: paid later at a counter. */
  public boolean isReferenceCode() {
    return type.equals("fawry_reference") || type.equals("kiosk");
  }

  /** {@code wallet:vodafone_cash}, {@code kiosk:aman}, {@code other:x}, {@code card}. */
  @Override
  public String toString() {
    return switch (type) {
      case "other" -> "other:" + nz(value);
      case "wallet", "bnpl" -> type + ":" + nz(provider);
      case "kiosk" -> "kiosk:" + nz(network);
      default -> type;
    };
  }

  /** The canonical shape: only the field the type carries. */
  public Method normalized() {
    return switch (type) {
      case "wallet", "bnpl" -> new Method(type, nz(provider), null, null);
      case "kiosk" -> new Method(type, null, nz(network), null);
      case "other" -> new Method(type, null, null, nz(value));
      default -> new Method(type, null, null, null);
    };
  }

  /** The JSON form: only the fields the type carries. */
  @Override
  public Json toJson() {
    Json.Obj out = Json.obj("type", type);
    switch (type) {
      case "wallet", "bnpl" -> out.put("provider", nz(provider));
      case "kiosk" -> out.put("network", nz(network));
      case "other" -> out.put("value", nz(value));
      default -> {}
    }
    return out;
  }

  /**
   * Parse a method's JSON form; IllegalArgumentException on an unknown type, provider or network.
   */
  public static Method parse(Json value) {
    if (!(value instanceof Json.Obj o)) {
      throw new IllegalArgumentException("a payment method must be an object");
    }
    String type = o.string("type", "");
    String provider = o.string("provider", "");
    String network = o.string("network", "");
    String v = o.string("value", "");
    if (!KINDS.contains(type)) {
      throw new IllegalArgumentException("unknown payment method type \"" + type + "\"");
    }
    return switch (type) {
      case "wallet" -> {
        if (!WALLET_PROVIDERS.contains(provider)) {
          throw new IllegalArgumentException("unknown wallet provider \"" + provider + "\"");
        }
        yield wallet(provider);
      }
      case "bnpl" -> {
        if (!BNPL_PROVIDERS.contains(provider)) {
          throw new IllegalArgumentException("unknown bnpl provider \"" + provider + "\"");
        }
        yield bnpl(provider);
      }
      case "kiosk" -> {
        if (!KIOSK_NETWORKS.contains(network)) {
          throw new IllegalArgumentException("unknown kiosk network \"" + network + "\"");
        }
        yield kiosk(network);
      }
      case "other" -> other(v);
      default -> simple(type);
    };
  }

  /**
   * Parse the stored string form ({@code wallet:vodafone_cash}, {@code card}); null when invalid.
   */
  public static Method parseString(String text) {
    int colon = text.indexOf(':');
    String kind = colon == -1 ? text : text.substring(0, colon);
    String rest = colon == -1 ? "" : text.substring(colon + 1);
    try {
      return switch (kind) {
        case "wallet", "bnpl" -> parse(Json.obj("type", kind, "provider", rest));
        case "kiosk" -> parse(Json.obj("type", kind, "network", rest));
        case "other" -> parse(Json.obj("type", kind, "value", rest));
        default -> parse(Json.obj("type", kind));
      };
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  /** Whether two methods are the same. */
  public boolean sameAs(Method other) {
    return other != null && toString().equals(other.toString());
  }

  private static String nz(String s) {
    return s == null ? "" : s;
  }
}
