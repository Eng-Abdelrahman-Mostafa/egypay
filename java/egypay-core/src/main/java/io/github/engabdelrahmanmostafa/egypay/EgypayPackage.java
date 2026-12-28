package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.Storage;
import io.github.engabdelrahmanmostafa.egypay.migrations.Migrations;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Installing egypay in an application: the manager on a database, its migrations, its routes and
 * its console commands. Build one with {@link #builder()}.
 */
public final class EgypayPackage {
  /** The version of the egypay specification this package implements. */
  public static final String SPEC_VERSION = Egypay.SPEC_VERSION;

  private final Egypay egypay;
  private final Database database;
  private final boolean withoutMigrations;

  private EgypayPackage(Builder b) {
    Config config = b.config;
    if (config == null) {
      Function<String, String> env = b.env != null ? b.env : Config.osEnv();
      config = Config.fromEnv(env);
      String storage = env.apply("EGYPAY_STORAGE");
      if (b.withoutMigrations && (storage == null || storage.isEmpty())) {
        config.storage = Storage.SCOPED;
      }
    }
    Egypay e = new Egypay(config);
    if (b.database != null) {
      e.setDatabase(b.database);
    }
    if (b.events != null) {
      e.setEvents(b.events);
    }
    if (b.queue != null) {
      e.setQueue(b.queue);
    }
    if (b.logger != null) {
      e.setLogger(b.logger);
    }
    if (b.tenancy != null) {
      e.setTenancy(b.tenancy);
    }
    if (b.configure != null) {
      b.configure.accept(e);
    }
    this.egypay = e;
    this.database = b.database;
    this.withoutMigrations = b.withoutMigrations;
  }

  /** How egypay is installed. */
  public static final class Builder {
    private Config config;
    private Function<String, String> env;
    private Database database;
    private TenantResolver tenancy;
    private EventDispatcher events;
    private JobDispatcher queue;
    private Logger logger;
    private Consumer<Egypay> configure;
    private boolean withoutMigrations;

    private Builder() {}

    /** The configuration (default: the EGYPAY_* variables of env). */
    public Builder config(Config c) {
      this.config = c;
      return this;
    }

    /**
     * Where the configuration is read from when config is not given (default: the process
     * environment).
     */
    public Builder env(Function<String, String> e) {
      this.env = e;
      return this;
    }

    /** Read the configuration from a map of EGYPAY_* names. */
    public Builder env(Map<String, String> vars) {
      this.env = Config.mapEnv(vars);
      return this;
    }

    /** The application's database. */
    public Builder database(Database db) {
      this.database = db;
      return this;
    }

    /** Enables tenants (see {@link Egypay#setTenancy}). */
    public Builder tenancy(TenantResolver t) {
      this.tenancy = t;
      return this;
    }

    /** Where egypay's events go. */
    public Builder events(EventDispatcher d) {
      this.events = d;
      return this;
    }

    /** How queued webhook processing is dispatched. */
    public Builder queue(JobDispatcher q) {
      this.queue = q;
      return this;
    }

    public Builder logger(Logger l) {
      this.logger = l;
      return this;
    }

    /** Adjusts the manager once it is built (extra drivers, a credentials resolver…). */
    public Builder configure(Consumer<Egypay> fn) {
      this.configure = fn;
      return this;
    }

    /**
     * Leave egypay's migrations out of migrate() (with a database per tenant, run tenantMigrations
     * in every tenant database instead). Unless EGYPAY_STORAGE is set, it also selects storage
     * scoped.
     */
    public Builder withoutMigrations(boolean without) {
      this.withoutMigrations = without;
      return this;
    }

    public EgypayPackage build() {
      return new EgypayPackage(this);
    }
  }

  /** A builder with nothing set. */
  public static Builder builder() {
    return new Builder();
  }

  /** The manager. */
  public Egypay egypay() {
    return egypay;
  }

  /**
   * Run egypay's migrations on the application's database (nothing with withoutMigrations); how
   * many ran.
   */
  public int migrate() {
    if (withoutMigrations || database == null) {
      return 0;
    }
    return Migrations.migrate(database, Migrations.allMigrations());
  }

  /** Serve one request to egypay's routes (404 when EGYPAY_ROUTES=false). */
  public Routes.Response serve(Routes.Request request, Ctx ctx) {
    if (!egypay.config().routes) {
      return new Routes.Response(
          404,
          Map.of("content-type", "application/json"),
          "{\"error\":\"not found\"}".getBytes(StandardCharsets.UTF_8));
    }
    return Routes.serve(egypay, request, egypay.bind(ctx));
  }

  /** serve in the background ctx. */
  public Routes.Response serve(Routes.Request request) {
    return serve(request, Ctx.BACKGROUND);
  }

  /** Run one of egypay's console commands ("egypay:reconcile --older-than 1"). */
  public Commands.Result command(String line, Ctx ctx) {
    return egypay.commands().run(line, ctx);
  }

  /** command in the background ctx. */
  public Commands.Result command(String line) {
    return command(line, Ctx.BACKGROUND);
  }
}
