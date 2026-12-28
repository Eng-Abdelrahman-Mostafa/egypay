package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.drivers.Drivers;
import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Mode;
import io.github.engabdelrahmanmostafa.egypay.json.Json;

/** Resolves one owner's config of a gateway. */
@FunctionalInterface
public interface CredentialsResolver {
  DriverConfig resolve(Ctx ctx, String owner, String name, Config base);

  /** Resolves every owner to the configured gateway (one merchant account). */
  static CredentialsResolver config() {
    return new ConfigCredentials();
  }

  /** Every owner uses the configured gateway. */
  final class ConfigCredentials implements CredentialsResolver {
    @Override
    public DriverConfig resolve(Ctx ctx, String owner, String name, Config base) {
      return base.driver(name);
    }
  }

  /**
   * Reads each tenant's own merchant accounts from its egypay data (the central config outside a
   * tenant). A tenant without settings for a gateway has the gateway unconfigured: it never
   * silently uses the central account, so a webhook signed with the central secret can't settle a
   * tenant's payment. Set fallback when tenants share the central account.
   */
  final class TenantCredentials implements CredentialsResolver {
    private final TenantResolver tenants;
    private final boolean fallback;

    public TenantCredentials(TenantResolver tenants) {
      this(tenants, false);
    }

    public TenantCredentials(TenantResolver tenants, boolean fallback) {
      this.tenants = tenants;
      this.fallback = fallback;
    }

    @Override
    public DriverConfig resolve(Ctx ctx, String owner, String name, Config base) {
      if (owner.equals(Tenancy.CENTRAL_OWNER) || tenants == null) {
        return base.driver(name);
      }
      Json.Obj data;
      try {
        data = tenants.tenant(ctx, owner);
      } catch (EgypayException e) {
        throw e;
      } catch (RuntimeException e) {
        throw EgypayException.framework(String.valueOf(e.getMessage()), e);
      }
      if (data == null) {
        throw EgypayException.notFound("tenant `" + owner + "`");
      }
      Json.Obj settings = null;
      if (data.get("drivers") instanceof Json.Obj drivers
          && drivers.get(name) instanceof Json.Obj entry) {
        settings = entry;
      }
      DriverConfig central = base.driver(name);
      if (settings == null) {
        if (fallback) {
          return central;
        }
        return new DriverConfig(central.driver(), name).mode(base.mode);
      }
      DriverConfig config =
          fallback ? central : new DriverConfig(central.driver(), name).mode(base.mode);
      return mergeTenantSettings(config, settings);
    }
  }

  /**
   * Merge a tenant's settings for one gateway onto base: "driver" and "mode" are recognised, the
   * keys the driver declares as secrets become credentials, everything else an option.
   */
  static DriverConfig mergeTenantSettings(DriverConfig base, Json.Obj settings) {
    if (settings.get("driver") instanceof Json.Str s && !s.value().isEmpty()) {
      base.driver(s.value());
    }
    ConfigKeys keys = Drivers.configKeys(base.driver());
    for (String key : settings.keys()) {
      Json value = settings.get(key);
      String text;
      if (value == null || value == Json.NULL) {
        continue;
      } else if (value instanceof Json.Str s) {
        text = s.value();
      } else if (value instanceof Json.Bool b) {
        text = b.value() ? "true" : "false";
      } else if (value instanceof Json.Num n) {
        text = n.text();
      } else {
        throw EgypayException.config("tenant setting `" + key + "` must be a scalar");
      }
      if (key.equals("driver")) {
        continue;
      }
      if (key.equals("mode")) {
        base.mode(Mode.parse(text));
      } else if (keys.secrets().contains(key)) {
        base.credential(key, text);
      } else {
        base.option(key, text);
      }
    }
    return base;
  }
}
