package io.github.engabdelrahmanmostafa.egypay.conformance.handlers;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.errorJson;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.obj;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.conformance.Vectors;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Secret;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.settings.CredentialMap;
import io.github.engabdelrahmanmostafa.egypay.settings.Credentials;
import io.github.engabdelrahmanmostafa.egypay.settings.Crypt;
import io.github.engabdelrahmanmostafa.egypay.settings.MemoryProvider;
import io.github.engabdelrahmanmostafa.egypay.settings.Php;
import io.github.engabdelrahmanmostafa.egypay.settings.Settings;
import io.github.engabdelrahmanmostafa.egypay.settings.Value;
import java.util.Map;
import java.util.function.Supplier;

/** The settings operations: Laravel Crypt, PHP serialization and settings-backed credentials. */
public final class SettingsHandlers {
  private SettingsHandlers() {}

  public static void register() {
    Registry.register("crypt.decrypt", SettingsHandlers::cryptDecrypt);
    // The loaded input keeps the suite file's object key order, which serialize keeps.
    Registry.register(
        "php.serialize",
        c -> attempt(() -> Json.obj("serialized", Php.serialize(c.input().get("value")))));
    Registry.register(
        "php.unserialize",
        c -> attempt(() -> Json.obj("value", Php.unserialize(str(c.input(), "serialized")))));
    Registry.register(
        "settings.looks_encrypted",
        c -> Json.obj("encrypted", Settings.looksEncrypted(str(c.input(), "value"))));
    Registry.register("settings.credentials", SettingsHandlers::credentials);
  }

  /** Run f; an egypay error becomes its vector form. */
  private static Json attempt(Supplier<Json> f) {
    try {
      return f.get();
    } catch (EgypayException e) {
      return errorJson(e);
    }
  }

  /** A config with its secrets exposed (test values). */
  private static Json configJson(DriverConfig config) {
    Json.Obj credentials = new Json.Obj();
    for (Map.Entry<String, Secret> e : config.credentials().entrySet()) {
      credentials.put(e.getKey(), e.getValue().expose());
    }
    Json.Obj options = new Json.Obj();
    config.options().forEach(options::put);
    return Json.obj(
        "name", config.name(),
        "driver", config.driver(),
        "mode", config.mode().wire(),
        "credentials", credentials,
        "options", options);
  }

  private static Json cryptDecrypt(Vectors.Case c) {
    Crypt crypt = Crypt.of(str(c.input(), "app_key"));
    String payload = str(c.input(), "payload");
    return attempt(
        () ->
            Json.obj(
                "value",
                c.input().isTrue("serialized")
                    ? crypt.decrypt(payload)
                    : Json.str(crypt.decryptString(payload))));
  }

  private static CredentialMap credentialMap(Json.Obj value) {
    CredentialMap m = new CredentialMap(str(value, "group"));
    Json.Arr fields = value.array("fields");
    for (Json f : fields == null ? new Json.Arr() : fields) {
      Json.Obj field = f instanceof Json.Obj o ? o : new Json.Obj();
      String key = str(field, "key");
      String property = str(field, "property");
      String kind = str(field, "kind");
      switch (kind) {
        case "option" -> m.field(key, property);
        case "secret" -> m.secret(key, property);
        case "encrypted" -> m.encrypted(key, property);
        case "maybe_encrypted" -> m.maybeEncrypted(key, property);
        default -> throw new IllegalArgumentException("unknown field kind " + kind);
      }
    }
    if (value.string("mode") != null) {
      m.modeField(value.string("mode"));
    }
    if (value.string("enabled") != null) {
      m.enabledField(value.string("enabled"));
    }
    if (value.string("driver") != null) {
      m.driver(value.string("driver"));
    }
    return m;
  }

  private static Json credentials(Vectors.Case c) {
    Json.Obj input = c.input();
    MemoryProvider provider = new MemoryProvider();
    Json.Arr rows = input.array("rows");
    for (Json r : rows == null ? new Json.Arr() : rows) {
      Json.Obj row = r instanceof Json.Obj o ? o : new Json.Obj();
      Json value = Settings.decodeOrderedJson(str(row, "payload"));
      provider.set(
          row.string("owner", ""),
          str(row, "group"),
          str(row, "name"),
          new Value(value, row.isTrue("locked")));
    }
    Crypt crypt = Crypt.of(str(input, "app_key"));
    String name = str(input, "name");
    Credentials reader =
        new Credentials(provider)
            .map(name, credentialMap(obj(input, "map")))
            .withCrypt(crypt)
            .inheritCentral(input.isTrue("inherit_central"));
    String owner = input.string("owner", "");
    try {
      return Json.obj("result", configJson(reader.read(Ctx.BACKGROUND, owner, name)));
    } catch (EgypayException e) {
      return errorJson(e);
    }
  }
}
