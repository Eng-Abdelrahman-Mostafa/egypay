package io.github.engabdelrahmanmostafa.egypay.conformance;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The conformance vector runner's shared pieces: loading suites, comparing JSON values, the vector
 * encodings (money minors as strings, bytes, errors).
 */
public final class Vectors {
  private Vectors() {}

  /** The repository root (system property {@code egypay.repo}, else two levels up). */
  public static final Path REPO = repo();

  public static final Path SPEC = REPO.resolve("spec");

  private static Path repo() {
    String p = System.getProperty("egypay.repo");
    if (p != null && !p.isBlank()) {
      return Path.of(p).toAbsolutePath().normalize();
    }
    Path here = Path.of("").toAbsolutePath();
    for (Path d = here; d != null; d = d.getParent()) {
      if (Files.isDirectory(d.resolve("spec").resolve("vectors"))) {
        return d;
      }
    }
    throw new IllegalStateException("cannot find the repository root from " + here);
  }

  /** One vector case. */
  public record Case(
      String id, String operation, String profile, Json.Obj input, Json expected, Suite suite) {}

  /** One suite file. */
  public record Suite(Path path, String name, String operation, Json.Obj raw, List<Case> cases) {}

  /** Thrown by a handler for a case this run can't execute (a driver not ported, no engine). */
  public static final class NotPorted extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public NotPorted(String message) {
      super(message);
    }
  }

  /** Load one suite file. */
  public static Suite load(Path path) {
    Json.Obj raw;
    try {
      raw = (Json.Obj) JsonCodec.decode(Files.readAllBytes(path));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    String name = raw.string("suite", "");
    String operation = raw.string("operation", "");
    String profile = raw.string("profile", "core");
    List<Case> cases = new ArrayList<>();
    Suite suite = new Suite(path, name, operation, raw, cases);
    Json.Arr items = raw.array("cases");
    if (items != null) {
      for (Json item : items) {
        Json.Obj m = (Json.Obj) item;
        cases.add(
            new Case(
                m.string("id"),
                m.string("operation", operation),
                m.string("profile", profile),
                m.object("input") != null ? m.object("input") : Json.obj(),
                m.has("expected") ? m.get("expected") : Json.NULL,
                suite));
      }
    }
    return suite;
  }

  /** Every suite under spec/vectors, sorted by path. */
  public static List<Suite> loadSuites() {
    try (Stream<Path> walk = Files.walk(SPEC.resolve("vectors"))) {
      return walk.filter(p -> p.toString().endsWith(".json"))
          .filter(p -> !p.getFileName().toString().startsWith("._"))
          .sorted()
          .map(Vectors::load)
          .toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** A fixture file's bytes. */
  public static byte[] fixture(String name) {
    try {
      return Files.readAllBytes(SPEC.resolve("fixtures").resolve(name));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Comparison

  /** JSON equality: key order irrelevant, arrays ordered, numbers compared as rationals. */
  public static boolean jsonEqual(Json a, Json b) {
    if (a instanceof Json.Num na || b instanceof Json.Num) {
      if (!(a instanceof Json.Num x) || !(b instanceof Json.Num y)) {
        return false;
      }
      try {
        return new BigDecimal(x.text()).compareTo(new BigDecimal(y.text())) == 0;
      } catch (NumberFormatException e) {
        return x.text().equals(y.text());
      }
    }
    if (a instanceof Json.Arr x) {
      if (!(b instanceof Json.Arr y) || x.size() != y.size()) {
        return false;
      }
      for (int i = 0; i < x.size(); i++) {
        if (!jsonEqual(x.get(i), y.get(i))) {
          return false;
        }
      }
      return true;
    }
    if (a instanceof Json.Obj x) {
      if (!(b instanceof Json.Obj y) || x.size() != y.size()) {
        return false;
      }
      for (Map.Entry<String, Json> e : x.entries()) {
        if (!y.has(e.getKey()) || !jsonEqual(e.getValue(), y.get(e.getKey()))) {
          return false;
        }
      }
      return true;
    }
    return a.equals(b);
  }

  /** "" when equal, else the difference. */
  public static String diff(Json actual, Json expected) {
    if (jsonEqual(actual, expected)) {
      return "";
    }
    return "expected " + JsonCodec.encode(expected) + "\n     got " + JsonCodec.encode(actual);
  }

  // ---------------------------------------------------------------------------------------------
  // Encodings

  private static boolean isMoneyShape(Json.Obj m) {
    return m.size() == 2 && m.has("minor") && m.get("currency") instanceof Json.Str;
  }

  /** A result in vector form: raw payloads dropped, money minors as strings. */
  public static Json toVector(Object value) {
    return strip(Json.copy(Json.of(value)));
  }

  private static Json strip(Json value) {
    if (value instanceof Json.Arr a) {
      List<Json> items = a.items();
      items.replaceAll(Vectors::strip);
      return a;
    }
    if (value instanceof Json.Obj o) {
      o.remove("raw");
      o.remove("raw_request");
      o.remove("raw_response");
      if (isMoneyShape(o)) {
        if (o.get("minor") instanceof Json.Num n) {
          o.put("minor", n.text());
        }
        return o;
      }
      for (String k : new ArrayList<>(o.keys())) {
        o.fields().put(k, strip(o.get(k)));
      }
      return o;
    }
    return value;
  }

  /** An error in vector form. */
  public static Json.Obj errorJson(Throwable error) {
    EgypayException e = EgypayException.of(error);
    Json.Obj out = Json.obj("error", e.codeString());
    switch (e.code()) {
      case NOT_CONFIGURED -> out.put("missing", e.missing());
      case UNSUPPORTED -> out.put("operation", e.operation());
      case PROVIDER ->
          out.put("status", e.status() != 0 ? Json.str(Integer.toString(e.status())) : Json.NULL);
      default -> {}
    }
    return out;
  }

  /** {@code {"result": …}} or the egypay error. Other throwables propagate. */
  public static Json.Obj resultJson(Supplier<?> run) {
    try {
      return Json.obj("result", toVector(run.get()));
    } catch (EgypayException e) {
      return errorJson(e);
    }
  }

  /** Bytes from {@code {"utf8": …}}, {@code {"base64": …}} or a base64 string. */
  public static byte[] bytes(Json value) {
    if (value instanceof Json.Str s) {
      return Base64.getDecoder().decode(s.value());
    }
    if (value instanceof Json.Obj o) {
      if (o.string("utf8") != null) {
        return o.string("utf8").getBytes(StandardCharsets.UTF_8);
      }
      if (o.string("base64") != null) {
        return Base64.getDecoder().decode(o.string("base64"));
      }
    }
    throw new IllegalArgumentException("bytes need `utf8` or `base64`: " + value);
  }

  /** Bytes in vector form: utf8 when valid, else base64. */
  public static Json.Obj bytesJson(byte[] b) {
    var decoder =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
    try {
      String text = decoder.decode(java.nio.ByteBuffer.wrap(b)).toString();
      return Json.obj("utf8", text);
    } catch (java.nio.charset.CharacterCodingException e) {
      return Json.obj("base64", Base64.getEncoder().encodeToString(b));
    }
  }

  public static String str(Json.Obj m, String key) {
    if (!(m.get(key) instanceof Json.Str s)) {
      throw new IllegalArgumentException("`" + key + "` is not a string in " + m);
    }
    return s.value();
  }

  public static String optStr(Json.Obj m, String key) {
    return m.string(key);
  }

  public static long integer(Json.Obj m, String key) {
    Long v = JsonText.toLong(m.get(key));
    if (v == null) {
      throw new IllegalArgumentException("`" + key + "` is not an integer: " + m.get(key));
    }
    return v;
  }

  public static Json.Obj obj(Json.Obj m, String key) {
    return m.objectOrEmpty(key);
  }

  public static Money money(Json value) {
    return Money.fromJson(value);
  }

  public static Json.Obj moneyJson(Money m) {
    return Json.obj("minor", Long.toString(m.minor()), "currency", m.currency());
  }

  /** String values of an object. */
  public static Map<String, String> stringMap(Json.Obj input, String key) {
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<String, Json> e : obj(input, key).entries()) {
      if (!(e.getValue() instanceof Json.Str s)) {
        throw new IllegalArgumentException(
            "`input." + key + "." + e.getKey() + "` must be a string");
      }
      out.put(e.getKey(), s.value());
    }
    return out;
  }

  /**
   * A string result with a signature when the input has a key, like the drivers' signing helpers.
   */
  public static Json.Obj signed(
      String message, Json.Obj input, java.util.function.BinaryOperator<String> sign) {
    Json.Obj out = Json.obj("message", message);
    if (input.get("key") instanceof Json.Str k) {
      out.put("signature", sign.apply(k.value(), message));
    }
    return out;
  }
}
