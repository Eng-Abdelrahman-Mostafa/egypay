package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.settings.Provider;
import io.github.engabdelrahmanmostafa.egypay.settings.Value;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Setting values from the environment, from each tenant's own data, and a cache over any provider.
 */
public final class SettingsSources {
  private SettingsSources() {}

  private static Json envSettingValue(String raw) {
    return JsonCodec.tryDecode(raw).orElse(Json.str(raw));
  }

  /**
   * Setting values from environment variables: EGYPAY__CURRENCY=SAR for the central application,
   * EGYPAY__TENANT_7__CURRENCY=SAR for tenant 7 (group uppercased, double underscores, the setting
   * name lowercased). A value that parses as JSON is used as JSON, anything else as a string.
   * EGYPAY__LOCKED__MODE sets a locked central value.
   */
  public static final class EnvSettings implements Provider {
    private final Map<String, String> vars;

    /** Settings read from the process environment on every lookup. */
    public EnvSettings() {
      this.vars = null;
    }

    /** Settings read from vars instead of the process environment (tests, dotenv maps). */
    public EnvSettings(Map<String, String> vars) {
      this.vars = new LinkedHashMap<>(vars);
    }

    @Override
    public Map<String, Value> load(Ctx ctx, String owner, String group) {
      Map<String, String> env = vars != null ? vars : System.getenv();
      String prefix = group.toUpperCase(Locale.ROOT) + "__";
      Map<String, Value> values = new LinkedHashMap<>();
      for (Map.Entry<String, String> e : env.entrySet()) {
        String key = e.getKey();
        if (!key.startsWith(prefix)) {
          continue;
        }
        String rest = key.substring(prefix.length());
        String raw = e.getValue();
        if (owner.equals(Tenancy.CENTRAL_OWNER)) {
          if (rest.startsWith("LOCKED__")) {
            values.put(
                rest.substring(8).toLowerCase(Locale.ROOT), new Value(envSettingValue(raw), true));
          } else if (!rest.startsWith("TENANT_")) {
            values.putIfAbsent(
                rest.toLowerCase(Locale.ROOT), new Value(envSettingValue(raw), false));
          }
          continue;
        }
        String tenantPrefix = "TENANT_" + owner.toUpperCase(Locale.ROOT) + "__";
        if (rest.startsWith(tenantPrefix)) {
          values.put(
              rest.substring(tenantPrefix.length()).toLowerCase(Locale.ROOT),
              new Value(envSettingValue(raw), false));
        }
      }
      return values;
    }
  }

  /**
   * A tenant's values from its own record: the egypay data the TenantResolver returns for it.
   * Central lookups, and groups other than egypay's, get nothing. It is the provider an application
   * gets when tenancy is on and it registers none.
   */
  public static final class TenantDataSettings implements Provider {
    private final Egypay egypay;

    public TenantDataSettings(Egypay egypay) {
      this.egypay = egypay;
    }

    @Override
    public Map<String, Value> load(Ctx ctx, String owner, String group) {
      Map<String, Value> values = new LinkedHashMap<>();
      if (owner.equals(Tenancy.CENTRAL_OWNER) || !group.equals(EgypaySettings.GROUP)) {
        return values;
      }
      TenantResolver tenants = egypay.tenancy();
      if (tenants == null) {
        return values;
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
        return values;
      }
      data.forEach((name, value) -> values.put(name, new Value(value, false)));
      return values;
    }
  }

  /** A provider's answers cached per owner and group for a TTL (60 seconds unless set). */
  public static final class CachedSettings implements Provider {
    private record Entry(long at, Map<String, Value> values) {}

    private final Provider inner;
    private volatile long ttlMs = 60_000;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    public CachedSettings(Provider inner) {
      this.inner = inner;
    }

    /** How long an answer is reused, in milliseconds. */
    public CachedSettings ttl(long ms) {
      ttlMs = ms;
      return this;
    }

    /** Drop every cached answer (call after changing stored values). */
    public void forgetAll() {
      entries.clear();
    }

    /** Drop the cached answers of owner. */
    public void forget(String owner) {
      for (Iterator<String> it = entries.keySet().iterator(); it.hasNext(); ) {
        if (it.next().startsWith(owner + "\u0000")) {
          it.remove();
        }
      }
    }

    @Override
    public Map<String, Value> load(Ctx ctx, String owner, String group) {
      String key = owner + "\u0000" + group;
      Entry entry = entries.get(key);
      long now = System.currentTimeMillis();
      if (entry != null && now - entry.at() < ttlMs) {
        return new LinkedHashMap<>(entry.values());
      }
      Map<String, Value> values = inner.load(ctx, owner, group);
      entries.put(key, new Entry(now, new LinkedHashMap<>(values)));
      return values;
    }
  }
}
