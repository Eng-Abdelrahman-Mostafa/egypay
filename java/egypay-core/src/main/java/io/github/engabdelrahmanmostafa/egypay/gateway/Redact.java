package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Redaction of provider payloads and texts. */
public final class Redact {
  private Redact() {}

  private static final Set<String> SENSITIVE =
      Set.of(
          "authorization",
          "apikey",
          "secretkey",
          "secret",
          "hmac",
          "hmacsecret",
          "password",
          "apipassword",
          "token",
          "authtoken",
          "paymenttoken",
          "clientsecret",
          "securekey",
          "serverkey",
          "privatekey",
          "publickey",
          "cvv",
          "cvc",
          "cardnumber",
          "pan",
          "cardtoken",
          "carddatatoken",
          "vendorkey",
          "providerkey",
          "signature",
          "securehash",
          "messagesignature",
          "hashkey",
          "hash",
          "sha512",
          "xkashiersignature",
          "myfatoorahsignature");

  /**
   * Whether a key's value is always redacted (compared lower case without {@code _} and {@code -}).
   */
  public static boolean isSensitiveKey(String key) {
    StringBuilder sb = new StringBuilder(key.length());
    key.codePoints()
        .forEach(
            ch -> {
              if (ch != '_' && ch != '-') {
                sb.append(new String(Character.toChars(ch)).toLowerCase(Locale.ROOT));
              }
            });
    return SENSITIVE.contains(sb.toString());
  }

  /** A JSON value with sensitive keys' values and every secret inside strings redacted. */
  public static Json value(Json value, List<String> secrets) {
    if (value == null) {
      return Json.NULL;
    }
    return switch (value) {
      case Json.Arr a -> {
        Json.Arr out = new Json.Arr();
        for (Json item : a) {
          out.items().add(value(item, secrets));
        }
        yield out;
      }
      case Json.Str s -> Json.str(text(s.value(), secrets));
      case Json.Obj o -> {
        Json.Obj out = new Json.Obj();
        o.forEach(
            (k, v) ->
                out.fields()
                    .put(
                        k,
                        isSensitiveKey(k) && !v.isNull()
                            ? Json.str(Secret.REDACTED)
                            : value(v, secrets)));
        yield out;
      }
      default -> value;
    };
  }

  /** A text with every secret (four bytes or more) replaced. */
  public static String text(String text, List<String> secrets) {
    for (String secret : secrets) {
      if (secret.getBytes(StandardCharsets.UTF_8).length >= 4 && text.contains(secret)) {
        text = text.replace(secret, Secret.REDACTED);
      }
    }
    return text;
  }
}
