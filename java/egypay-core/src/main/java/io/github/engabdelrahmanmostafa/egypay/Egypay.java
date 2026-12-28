package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.circuit.Breaker;
import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.TxFrame;
import io.github.engabdelrahmanmostafa.egypay.drivers.Drivers;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.fees.Schedule;
import io.github.engabdelrahmanmostafa.egypay.fx.Fx;
import io.github.engabdelrahmanmostafa.egypay.fx.RateSource;
import io.github.engabdelrahmanmostafa.egypay.fx.Rates;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Gateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.HttpKeyStore;
import io.github.engabdelrahmanmostafa.egypay.gateway.KeyStore;
import io.github.engabdelrahmanmostafa.egypay.gateway.Storage;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.settings.Crypt;
import io.github.engabdelrahmanmostafa.egypay.settings.Provider;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * egypay's gateway manager: the configuration, the drivers, the credentials resolver, circuit
 * breakers, the event dispatcher and (optionally) the database egypay's tables live in. Build
 * payments with {@link #payments()}, serve egypay's HTTP routes with {@link #serve} and run its
 * console commands with {@link #commands()}.
 *
 * <p>Configure the manager before use (the setters return the manager); do not change it while
 * requests use it.
 */
public final class Egypay {
  /** The egypay specification version this package implements. */
  public static final String SPEC_VERSION = "1.0.1";

  /** This package's version. */
  public static final String VERSION = "0.1.0";

  private final Config config;
  private final Map<String, Gateway> gateways = new ConcurrentHashMap<>();
  private final Map<String, Gateway> fakes = new ConcurrentHashMap<>();
  private volatile CredentialsResolver resolver = new CredentialsResolver.ConfigCredentials();
  private volatile KeyStore keys = new HttpKeyStore();
  private volatile EventDispatcher events;
  private volatile Database conn;
  private volatile TenantResolver tenants;
  private volatile JobDispatcher queue;
  private volatile Logger logger = Logger.NOOP;
  private final Breaker circuits;

  // The routed checkout's state.
  private volatile Schedule fees = new Schedule();
  private volatile Rates rates = new Rates(null);
  private volatile List<RulesSource> sources = List.of();
  private volatile boolean explicitSources = false;
  private volatile List<Provider> settings = List.of();
  private volatile AdminGate gate;

  // Extras: the application encrypter and the payout drivers.
  private volatile Crypt crypt;
  private final Map<String, PayoutGateway> payouts = new ConcurrentHashMap<>();

  /** A manager for the default configuration with every built-in driver. */
  public Egypay() {
    this(Config.defaults());
  }

  /** A manager for config with every built-in driver. */
  public Egypay(Config config) {
    this.config = config;
    for (Gateway g : Drivers.all()) {
      gateways.put(g.name(), g);
    }
    this.circuits =
        new Breaker(config.routing.circuitThreshold, config.routing.circuitCooldown * 1000);
    if (!config.routing.rates.isEmpty()) {
      try {
        this.rates = new Rates(Fx.parseStaticRates(config.routing.rates));
      } catch (RuntimeException e) {
        // unreadable rates: no rate source
      }
    }
    PayoutGateway fake = new FakePayouts();
    payouts.put(fake.name(), fake);
  }

  /** A manager for the configuration read from the process environment. */
  public static Egypay fromEnv() {
    return new Egypay(Config.fromEnv());
  }

  /** The configuration (do not change it after the manager is in use). */
  public Config config() {
    return config;
  }

  /** The per-(owner, gateway) circuit breakers. */
  public Breaker circuits() {
    return circuits;
  }

  /** Run egypay's queries on db (a transaction already running on it is joined). */
  public Egypay setDatabase(Database db) {
    this.conn = db;
    return this;
  }

  /** The database set with setDatabase (null when none). */
  public Database database() {
    return conn;
  }

  /** Where egypay's events are dispatched (null: nowhere). */
  public Egypay setEvents(EventDispatcher dispatcher) {
    this.events = dispatcher;
    return this;
  }

  /**
   * Enable tenants: URLs carry the tenant, and (unless resolveCredentialsWith chose otherwise) each
   * tenant's credentials come from its egypay data (no fallback to the central account).
   */
  public Egypay setTenancy(TenantResolver resolver) {
    this.tenants = resolver;
    if (this.resolver instanceof CredentialsResolver.ConfigCredentials && resolver != null) {
      this.resolver = new CredentialsResolver.TenantCredentials(resolver);
    }
    return this;
  }

  /** The tenant resolver (null without tenancy). */
  public TenantResolver tenancy() {
    return tenants;
  }

  /** How queued webhook processing is dispatched; without one it runs during the request. */
  public Egypay setQueue(JobDispatcher dispatcher) {
    this.queue = dispatcher;
    return this;
  }

  /** The queue (null when none). */
  public JobDispatcher queue() {
    return queue;
  }

  /** The logger (a no-op logger when unset). */
  public Egypay setLogger(Logger l) {
    this.logger = l == null ? Logger.NOOP : l;
    return this;
  }

  /** The logger. */
  public Logger log() {
    return logger;
  }

  /** Where drivers that verify with fetched public keys read them. */
  public Egypay setKeyStore(KeyStore k) {
    this.keys = k;
    return this;
  }

  /** How each owner's gateway configs are resolved. */
  public Egypay resolveCredentialsWith(CredentialsResolver r) {
    this.resolver = r;
    return this;
  }

  /** Add (or replace) a driver under its own name. */
  public Egypay extend(Gateway g) {
    return extendAs(g.name(), g);
  }

  /** Add (or replace) a driver under name. */
  public Egypay extendAs(String name, Gateway g) {
    gateways.put(name, g);
    return this;
  }

  /**
   * Make the gateway named name use a fresh fake driver (whatever driver its config names) and
   * return it, so a test can script the provider.
   */
  public FakeGateway fake(String name) {
    FakeGateway g = new FakeGateway();
    fakes.put(name, g);
    return g;
  }

  /** Whether a driver is named name. */
  public boolean has(String name) {
    return gateways.containsKey(name);
  }

  /** The drivers' names, sorted. */
  public List<String> names() {
    return new ArrayList<>(new TreeSet<>(gateways.keySet()));
  }

  /** The driver named name. */
  public Gateway gateway(String name) {
    Gateway g = gateways.get(name);
    if (g == null) {
      throw EgypayException.unknownDriver(name);
    }
    return g;
  }

  /** ctx bound to egypay's database (as it is when no database was set). */
  public Ctx bind(Ctx ctx) {
    Database d = conn;
    return d == null ? ctx : ctx.withDatabase(d);
  }

  /** Send an event to the dispatcher (nothing without one), outside any transaction. */
  public void dispatch(EgypayEvent event, Ctx ctx) {
    EventDispatcher d = events;
    if (d == null) {
      return;
    }
    TxFrame.outside(() -> d.dispatch(event, ctx));
  }

  /** Send an event, logging a listener's error. */
  void dispatchLogged(Ctx ctx, EgypayEvent event) {
    try {
      dispatch(event, ctx);
    } catch (RuntimeException e) {
      logger.error("an egypay event listener failed", Map.of("error", String.valueOf(e)));
    }
  }

  /** The payment service on the current owner's records. */
  public Payments payments() {
    return new Payments(this);
  }

  /** Gateway name of the owner ctx stands for. */
  public Driver driver(String name, Ctx ctx) {
    return driverFor(Tenancy.currentOwner(ctx), name, ctx);
  }

  /** Gateway name with owner's credentials. */
  public Driver driverFor(String owner, String name, Ctx ctx) {
    // Bound to egypay's database, so a resolver reading a settings table finds its connection.
    DriverConfig c = resolver.resolve(bind(ctx), owner, name, config);
    if (c.name().isEmpty()) {
      c.name(name);
    }
    if (c.driver().isEmpty()) {
      c.driver(c.name());
    }
    Gateway g = fakes.get(name);
    if (g == null) {
      g = gateways.get(c.driver());
      if (g == null) {
        g = gateways.get(name);
      }
      if (g == null) {
        throw EgypayException.unknownDriver(c.driver());
      }
    }
    return new Driver(g, c, owner, circuits, keys);
  }

  /**
   * The gateway a call without one uses: the tenant's own default (its egypay data's "default")
   * inside a tenant, else the configured default.
   */
  public String defaultDriverName(Ctx ctx) {
    String tenant = Tenancy.currentTenant(ctx);
    TenantResolver t = tenants;
    if (tenant != null && t != null) {
      try {
        Json.Obj data = t.tenant(ctx, tenant);
        if (data != null && data.get("default") instanceof Json.Str s && !s.value().isEmpty()) {
          return s.value();
        }
      } catch (RuntimeException e) {
        // the configured default
      }
    }
    return config.defaultGateway;
  }

  /** A driver for an explicit config (no owner, no circuit). */
  public Driver driverWith(DriverConfig c) {
    return new Driver(gateway(c.driver()), c, Tenancy.CENTRAL_OWNER, null, keys);
  }

  // Routes and commands.

  /** Serve one request to egypay's routes (paths under /{prefix}/). */
  public Routes.Response serve(Routes.Request request, Ctx ctx) {
    return Routes.serve(this, request, bind(ctx));
  }

  /** Serve one request to egypay's routes in the background ctx. */
  public Routes.Response serve(Routes.Request request) {
    return serve(request, Ctx.BACKGROUND);
  }

  /** egypay's console commands. */
  public Commands commands() {
    return new Commands(this);
  }

  // Storage.

  /**
   * The database owner's rows live in under the configured storage (null: the caller's ctx
   * decides).
   */
  public Database storageDatabase(String owner, Ctx ctx) {
    Database central = conn;
    if (config.storage != Storage.SCOPED || owner.equals(Tenancy.CENTRAL_OWNER)) {
      return central;
    }
    if (tenants instanceof TenantDatabases td) {
      Database tenant = td.tenantDatabase(ctx, owner);
      if (tenant != null) {
        return tenant;
      }
    }
    return central;
  }

  /** ctx bound to the database owner's rows live in. */
  public Ctx storage(Ctx ctx, String owner) {
    Database d = storageDatabase(owner, ctx);
    return d == null ? ctx : ctx.withDatabase(d);
  }

  // Routing state.

  /** The fee schedule (gateway costs, commissions, customer surcharges). */
  public Schedule fees() {
    return fees;
  }

  /** Replace the fee schedule. */
  public Egypay setFees(Schedule schedule) {
    this.fees = schedule == null ? new Schedule() : schedule;
    return this;
  }

  /** The exchange-rate source (static rates from EGYPAY_FX_RATES unless replaced). */
  public Rates rates() {
    return rates;
  }

  /** Replace the exchange-rate source. */
  public Egypay setRates(RateSource source) {
    this.rates = new Rates(source);
    return this;
  }

  /** Replace where routing rules come from, in order. */
  public Egypay setRulesSources(RulesSource... s) {
    this.sources = List.of(s);
    this.explicitSources = true;
    return this;
  }

  /**
   * Where routing rules come from: the sources set with setRulesSources, else the configured rules
   * (EGYPAY_ROUTING_RULES), the egypay.routing_rules setting, and the payment_routing_rules table
   * when EGYPAY_ROUTING_RULES_TABLE is on.
   */
  public List<RulesSource> rulesSources() {
    if (explicitSources) {
      return sources;
    }
    List<RulesSource> out = new ArrayList<>();
    Config.RoutingConfig r = config.routing;
    if (r.rules != null || !r.rulesError.isEmpty()) {
      out.add(RulesSources.configRulesFrom(r));
    }
    out.add(new RulesSources.SettingsRules(this));
    if (r.rulesTable) {
      out.add(new RulesSources.DatabaseRules());
    }
    return out;
  }

  /** Install the gate of the routing admin routes (without one they answer 403). */
  public Egypay setRoutingAdminGate(AdminGate g) {
    this.gate = g;
    return this;
  }

  /** The routing admin gate (null when none). */
  public AdminGate routingAdminGate() {
    return gate;
  }

  /** Apply owner's egypay settings (per-gateway availability options) to a driver. */
  Driver withOwnerSettings(Ctx ctx, String owner, Driver driver) {
    EgypaySettings s = ownerSettings(owner, ctx);
    if (s == null) {
      return driver;
    }
    DriverConfig c = driver.config().copy();
    s.apply(c);
    return driver.withConfig(c);
  }

  // Settings.

  /** Where per-owner settings come from, in order: a later provider wins over an earlier one. */
  public Egypay setSettingsProviders(Provider... providers) {
    this.settings = List.of(providers);
    return this;
  }

  /** The registered settings providers (with tenancy and none registered: each tenant's data). */
  public List<Provider> settingsProviders() {
    List<Provider> providers = settings;
    if (providers.isEmpty() && tenants != null) {
      return List.of(new SettingsSources.TenantDataSettings(this));
    }
    return providers;
  }

  /** Owner's egypay settings, null when no settings provider is registered. */
  public EgypaySettings ownerSettings(String owner, Ctx ctx) {
    List<Provider> providers = settingsProviders();
    if (providers.isEmpty()) {
      return null;
    }
    Map<String, Json> merged =
        EgypaySettings.resolve(bind(ctx), providers, owner, EgypaySettings.GROUP);
    return EgypaySettings.fromMap(owner, config, merged);
  }

  // Extras.

  /**
   * The encrypter of saved card tokens and payout destinations (null: APP_KEY from the
   * environment).
   */
  public Egypay setEncrypter(Crypt c) {
    this.crypt = c;
    return this;
  }

  /**
   * The application encrypter: the one set with setEncrypter, else APP_KEY from the environment.
   */
  public Crypt encrypter() {
    Crypt c = crypt;
    return c != null ? c : Crypt.fromEnv();
  }

  /** Add (or replace) a payout driver under its name. */
  public Egypay extendPayouts(PayoutGateway g) {
    payouts.put(g.name(), g);
    return this;
  }

  /** The payout driver named driver. */
  public PayoutGateway payoutGateway(String driver) {
    PayoutGateway g = payouts.get(driver);
    if (g == null) {
      throw EgypayException.unknownDriver(driver);
    }
    return g;
  }
}
