package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Capabilities;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Operation;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * egypay's console commands: egypay:drivers, egypay:reconcile, egypay:webhooks:retry, egypay:outbox
 * and the routing commands (egypay:routing:simulate, egypay:routing:validate,
 * egypay:routing:export). The scoped ones take --tenant ID (repeatable), --central and
 * --all-tenants. Run them from any console or scheduler with {@link #run(String, List,
 * PrintStream)} or {@link #run(String)}.
 */
public final class Commands {
  private final Egypay e;

  public Commands(Egypay e) {
    this.e = e;
  }

  /** Where a command writes. */
  public interface Console {
    void line(String text);

    void info(String text);

    void warn(String text);

    void error(String text);

    void table(List<String> headers, List<List<String>> rows);
  }

  /** A console that collects what is written as lines of text. */
  public static final class BufferConsole implements Console {
    private final List<String> lines = new ArrayList<>();

    @Override
    public void line(String text) {
      lines.add(text);
    }

    @Override
    public void info(String text) {
      lines.add(text);
    }

    @Override
    public void warn(String text) {
      lines.add(text);
    }

    @Override
    public void error(String text) {
      lines.add(text);
    }

    @Override
    public void table(List<String> headers, List<List<String>> rows) {
      lines.add(String.join(" | ", headers));
      for (List<String> row : rows) {
        lines.add(String.join(" | ", row));
      }
    }

    /** The lines written. */
    public List<String> lines() {
      return List.copyOf(lines);
    }

    /** Everything written, one line each. */
    public String output() {
      StringBuilder sb = new StringBuilder();
      for (String l : lines) {
        sb.append(l).append('\n');
      }
      return sb.toString();
    }
  }

  /** A console writing every line to a stream. */
  public static Console printTo(PrintStream out) {
    BufferConsole format = new BufferConsole();
    return new Console() {
      private void flush() {
        for (String l : format.lines()) {
          out.println(l);
        }
        format.lines.clear();
      }

      @Override
      public void line(String text) {
        format.line(text);
        flush();
      }

      @Override
      public void info(String text) {
        format.info(text);
        flush();
      }

      @Override
      public void warn(String text) {
        format.warn(text);
        flush();
      }

      @Override
      public void error(String text) {
        format.error(text);
        flush();
      }

      @Override
      public void table(List<String> headers, List<List<String>> rows) {
        format.table(headers, rows);
        flush();
      }
    };
  }

  /** A flag's kind. */
  public enum Kind {
    BOOL,
    UINT,
    INT,
    LIST,
    STRING
  }

  /** A flag definition: a value flag takes the next argument (or --name=value). */
  public record FlagSpec(String name, Kind kind, Object defaultValue) {
    public FlagSpec(String name, Kind kind) {
      this(name, kind, null);
    }
  }

  /** Parsed flags. */
  public static final class Flags {
    private final Map<String, Object> values = new LinkedHashMap<>();

    void set(String name, Object value) {
      values.put(name, value);
    }

    /** A string flag's value ("" when unset). */
    public String string(String name) {
      return values.get(name) instanceof String s ? s : "";
    }

    /** A number flag's value. */
    public long number(String name) {
      return values.get(name) instanceof Long l ? l : 0;
    }

    /** A bool flag's value. */
    public boolean bool(String name) {
      return Boolean.TRUE.equals(values.get(name));
    }

    /** A list flag's values. */
    @SuppressWarnings("unchecked")
    public List<String> list(String name) {
      return values.get(name) instanceof List<?> l ? (List<String>) l : List.of();
    }
  }

  /** A console command. */
  public interface Command {
    String name();

    String description();

    /** The flags the command takes. */
    List<FlagSpec> flags();

    /** Run it; the exit code (0: success). */
    int run(Ctx ctx, Flags flags, Console out);
  }

  /** The outcome of a command run: what it printed and its exit code. */
  public record Result(String output, int exitCode) {}

  private static final Set<String> TRUE = Set.of("1", "t", "true", "T", "TRUE", "True");

  /** Parse args against specs (Go flag syntax: -name or --name, value as next arg or after =). */
  public static Flags parseFlags(List<FlagSpec> specs, List<String> args) {
    Flags flags = new Flags();
    for (FlagSpec spec : specs) {
      switch (spec.kind()) {
        case BOOL -> flags.set(spec.name(), false);
        case LIST -> flags.set(spec.name(), new ArrayList<String>());
        case STRING ->
            flags.set(spec.name(), spec.defaultValue() == null ? "" : spec.defaultValue());
        default ->
            flags.set(
                spec.name(),
                spec.defaultValue() == null ? 0L : ((Number) spec.defaultValue()).longValue());
      }
    }
    for (int i = 0; i < args.size(); i++) {
      String arg = args.get(i);
      if (!arg.startsWith("-") || arg.equals("-") || arg.equals("--")) {
        throw EgypayException.invalidRequest("unexpected argument `" + arg + "`");
      }
      String name = arg.startsWith("--") ? arg.substring(2) : arg.substring(1);
      String value = null;
      int eq = name.indexOf('=');
      if (eq >= 0) {
        value = name.substring(eq + 1);
        name = name.substring(0, eq);
      }
      FlagSpec spec = null;
      for (FlagSpec s : specs) {
        if (s.name().equals(name)) {
          spec = s;
        }
      }
      if (spec == null) {
        throw EgypayException.invalidRequest("flag provided but not defined: -" + name);
      }
      if (spec.kind() == Kind.BOOL) {
        flags.set(name, value == null || TRUE.contains(value));
        continue;
      }
      if (value == null) {
        if (i + 1 >= args.size()) {
          throw EgypayException.invalidRequest("flag needs an argument: -" + name);
        }
        value = args.get(++i);
      }
      switch (spec.kind()) {
        case LIST -> {
          List<String> list = new ArrayList<>(flags.list(name));
          list.add(value);
          flags.set(name, list);
        }
        case STRING -> flags.set(name, value);
        default -> {
          boolean ok =
              spec.kind() == Kind.UINT ? value.matches("^\\d+$") : value.matches("^-?\\d+$");
          long parsed = 0;
          if (ok) {
            try {
              parsed = Long.parseLong(value);
            } catch (NumberFormatException err) {
              ok = false;
            }
          }
          if (!ok) {
            throw EgypayException.invalidRequest(
                "invalid value \"" + value + "\" for flag -" + name);
          }
          flags.set(name, parsed);
        }
      }
    }
    return flags;
  }

  /** The --tenant (repeatable), --all-tenants and --central flags of a scoped command. */
  public static final List<FlagSpec> SCOPE_FLAGS =
      List.of(
          new FlagSpec("tenant", Kind.LIST),
          new FlagSpec("all-tenants", Kind.BOOL),
          new FlagSpec("central", Kind.BOOL));

  /** The owner keys a scoped command runs for ("" is the central application). */
  public static List<String> scopeKeys(Egypay e, Ctx ctx, Flags flags) {
    if (flags.bool("all-tenants")) {
      TenantResolver tenants = e.tenancy();
      if (tenants == null) {
        throw EgypayException.config("--all-tenants needs tenancy");
      }
      List<String> keys;
      try {
        keys = new ArrayList<>(tenants.tenants(ctx));
      } catch (RuntimeException err) {
        throw EgypayException.framework(String.valueOf(err.getMessage()), err);
      }
      Collections.sort(keys);
      keys.add("");
      return keys;
    }
    List<String> tenants = flags.list("tenant");
    if (tenants.isEmpty()) {
      return List.of("");
    }
    List<String> keys = new ArrayList<>(tenants);
    if (flags.bool("central")) {
      keys.add("");
    }
    return keys;
  }

  /** "central" or "tenant KEY". */
  static String scopeLabel(String key) {
    return key.isEmpty() ? "central" : "tenant " + key;
  }

  /** The context and payment service of one owner. */
  record Owned(Ctx ctx, Payments payments) {}

  static Owned inOwner(Egypay e, Ctx ctx, String key) {
    Scope scope = key.equals(Tenancy.CENTRAL_OWNER) ? Scope.CENTRAL : Scope.tenant(key);
    return new Owned(Tenancy.withTenant(ctx, key), e.payments().scope(scope));
  }

  /** Minutes as milliseconds, at most 100 years. */
  private static long clampMinutes(long minutes) {
    return Math.min(minutes, 52_560_000L) * 60_000L;
  }

  private static int limitOf(Flags flags) {
    long limit = flags.number("limit");
    return (int) Math.max(Math.min(limit, Integer.MAX_VALUE), Integer.MIN_VALUE);
  }

  private static String messageOf(Throwable error) {
    return String.valueOf(error.getMessage());
  }

  /** egypay:drivers lists the payment gateways, their configuration and capabilities. */
  static final class DriversCommand implements Command {
    private final Egypay e;

    DriversCommand(Egypay e) {
      this.e = e;
    }

    @Override
    public String name() {
      return "egypay:drivers";
    }

    @Override
    public String description() {
      return "List the payment gateways, their configuration and capabilities";
    }

    @Override
    public List<FlagSpec> flags() {
      return List.of();
    }

    @Override
    public int run(Ctx ctx, Flags flags, Console out) {
      List<String> names = new ArrayList<>(e.config().driverNames());
      for (String name : e.names()) {
        if (!names.contains(name)) {
          names.add(name);
        }
      }
      Collections.sort(names);
      String owner = Tenancy.currentOwner(ctx);
      List<List<String>> rows = new ArrayList<>();
      for (String name : names) {
        Driver driver;
        try {
          driver = e.driverFor(owner, name, ctx);
        } catch (RuntimeException err) {
          continue;
        }
        Capabilities caps = driver.capabilities();
        List<String> missing = driver.gateway().configKeys().missing(driver.config());
        String configured =
            !missing.isEmpty() ? "no (missing " + String.join(", ", missing) + ")" : "yes";
        if (!driver.config().isEnabled()) {
          configured += ", disabled";
        }
        String proof = caps.signatureCoversOutcome() ? "signature" : "inquiry";
        List<String> ops = new ArrayList<>();
        for (Operation op : caps.operations()) {
          ops.add(op.wire());
        }
        rows.add(
            List.of(
                name,
                driver.config().driver(),
                driver.config().mode().wire(),
                configured,
                String.join(", ", ops),
                String.join(", ", caps.methods()),
                proof));
      }
      out.table(
          List.of("Name", "Driver", "Mode", "Configured", "Operations", "Methods", "Webhook proof"),
          rows);
      out.info("default driver: " + e.config().defaultGateway);
      return 0;
    }
  }

  /** egypay:reconcile inquires open payments the provider never confirmed. */
  static final class ReconcileCommand implements Command {
    private final Egypay e;

    ReconcileCommand(Egypay e) {
      this.e = e;
    }

    @Override
    public String name() {
      return "egypay:reconcile";
    }

    @Override
    public String description() {
      return "Inquire open payments the provider never confirmed";
    }

    @Override
    public List<FlagSpec> flags() {
      List<FlagSpec> out = new ArrayList<>();
      out.add(new FlagSpec("older-than", Kind.UINT, 0L));
      out.add(new FlagSpec("limit", Kind.INT, 500L));
      out.addAll(SCOPE_FLAGS);
      return out;
    }

    @Override
    public int run(Ctx ctx, Flags flags, Console out) {
      List<String> keys = scopeKeys(e, ctx, flags);
      long minutes = flags.number("older-than");
      if (minutes == 0) {
        minutes = e.config().reconcileAfter;
      }
      long failures = 0;
      for (String key : keys) {
        Owned o = inOwner(e, ctx, key);
        Payments.ReconcileReport report;
        try {
          report = o.payments().reconcile(clampMinutes(minutes), limitOf(flags), o.ctx());
        } catch (RuntimeException err) {
          out.error(scopeLabel(key) + ": " + messageOf(err));
          failures++;
          continue;
        }
        out.line(
            scopeLabel(key)
                + ": "
                + report.checked()
                + " checked, "
                + report.changed()
                + " changed, "
                + report.failed().size()
                + " failed");
        for (Payments.ReconcileFailure f : report.failed()) {
          out.warn(f.reference() + ": " + f.error());
        }
        failures += report.failed().size();
      }
      return failures > 0 ? 1 : 0;
    }
  }

  /** egypay:webhooks:retry processes again the stored webhooks whose processing failed. */
  static final class RetryWebhooksCommand implements Command {
    private final Egypay e;

    RetryWebhooksCommand(Egypay e) {
      this.e = e;
    }

    @Override
    public String name() {
      return "egypay:webhooks:retry";
    }

    @Override
    public String description() {
      return "Process again the stored webhooks whose processing failed";
    }

    @Override
    public List<FlagSpec> flags() {
      List<FlagSpec> out = new ArrayList<>();
      out.add(new FlagSpec("older-than", Kind.UINT, 1L));
      out.add(new FlagSpec("limit", Kind.INT, 500L));
      out.add(new FlagSpec("max-attempts", Kind.INT, 20L));
      out.addAll(SCOPE_FLAGS);
      return out;
    }

    @Override
    public int run(Ctx ctx, Flags flags, Console out) {
      List<String> keys = scopeKeys(e, ctx, flags);
      long failures = 0;
      for (String key : keys) {
        Owned o = inOwner(e, ctx, key);
        Webhooks.Retry result;
        try {
          result =
              o.payments()
                  .retryWebhooks(
                      clampMinutes(flags.number("older-than")),
                      limitOf(flags),
                      flags.number("max-attempts"),
                      o.ctx());
        } catch (RuntimeException err) {
          out.error(scopeLabel(key) + ": " + messageOf(err));
          failures++;
          continue;
        }
        out.line(
            scopeLabel(key)
                + ": "
                + result.tried()
                + " retried, "
                + result.succeeded()
                + " processed");
        failures += result.tried() - result.succeeded();
      }
      return failures > 0 ? 1 : 0;
    }
  }

  /** egypay:outbox delivers the payment events whose delivery failed. */
  static final class DeliverOutboxCommand implements Command {
    private final Egypay e;

    DeliverOutboxCommand(Egypay e) {
      this.e = e;
    }

    @Override
    public String name() {
      return "egypay:outbox";
    }

    @Override
    public String description() {
      return "Deliver the payment events whose delivery failed";
    }

    @Override
    public List<FlagSpec> flags() {
      List<FlagSpec> out = new ArrayList<>();
      out.add(new FlagSpec("older-than", Kind.UINT, 1L));
      out.add(new FlagSpec("limit", Kind.INT, 500L));
      out.addAll(SCOPE_FLAGS);
      return out;
    }

    @Override
    public int run(Ctx ctx, Flags flags, Console out) {
      List<String> keys = scopeKeys(e, ctx, flags);
      long failures = 0;
      for (String key : keys) {
        Owned o = inOwner(e, ctx, key);
        Outbox.Delivery result;
        try {
          result =
              o.payments()
                  .deliverOutbox(clampMinutes(flags.number("older-than")), limitOf(flags), o.ctx());
        } catch (RuntimeException err) {
          out.error(scopeLabel(key) + ": " + messageOf(err));
          failures++;
          continue;
        }
        out.line(
            scopeLabel(key)
                + ": "
                + result.tried()
                + " pending, "
                + result.delivered()
                + " delivered");
        failures += result.tried() - result.delivered();
      }
      return failures > 0 ? 1 : 0;
    }
  }

  /** egypay's console commands. */
  public List<Command> all() {
    return List.of(
        new DriversCommand(e),
        new ReconcileCommand(e),
        new RetryWebhooksCommand(e),
        new DeliverOutboxCommand(e),
        new RoutingAdmin.SimulateRoutingCommand(e),
        new RoutingAdmin.ValidateRoutingCommand(e),
        new RoutingAdmin.ExportRoutingCommand(e));
  }

  /** The command named name (null when none). */
  public Command find(String name) {
    for (Command c : all()) {
      if (c.name().equals(name)) {
        return c;
      }
    }
    return null;
  }

  /**
   * Run the command name with args (Go flag syntax) in ctx, writing to out; its exit code. An error
   * a command throws propagates.
   */
  public int run(String name, List<String> args, Console out, Ctx ctx) {
    Command command = find(name);
    if (command == null) {
      throw EgypayException.invalidRequest("no command `" + name + "`");
    }
    Flags flags = parseFlags(command.flags(), args);
    return command.run(e.bind(ctx), flags, out);
  }

  /** Run the command name with args, writing to out (background ctx); its exit code. */
  public int run(String name, List<String> args, PrintStream out) {
    return run(name, args, printTo(out), Ctx.BACKGROUND);
  }

  /**
   * Run the command a line names ("egypay:reconcile --older-than 1") with ctx: what it printed and
   * its exit code.
   */
  public Result run(String line, Ctx ctx) {
    List<String> fields = new ArrayList<>();
    for (String f : line.trim().split("\\s+")) {
      if (!f.isEmpty()) {
        fields.add(f);
      }
    }
    if (fields.isEmpty()) {
      throw EgypayException.invalidRequest("no command");
    }
    BufferConsole out = new BufferConsole();
    int code = run(fields.get(0), fields.subList(1, fields.size()), out, ctx);
    return new Result(out.output(), code);
  }

  /** run(line) in the background ctx. */
  public Result run(String line) {
    return run(line, Ctx.BACKGROUND);
  }

  static List<String> listOf(String... items) {
    return Arrays.asList(items);
  }
}
