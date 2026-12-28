package io.github.engabdelrahmanmostafa.egypay.conformance;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;

/** The operation registry: every handler module registers its operations here. */
public final class Registry {
  private Registry() {}

  /** Runs one case and returns the JSON compared with {@code expected}. */
  @FunctionalInterface
  public interface Handler {
    Json run(Vectors.Case c) throws Exception;
  }

  /**
   * One {@code input.function} of a {@code signature.<driver>} or {@code status_map.<driver>}
   * table.
   */
  @FunctionalInterface
  public interface Func extends Function<Json.Obj, Json> {}

  private static final Map<String, Handler> HANDLERS = new LinkedHashMap<>();
  private static final Map<String, Map<String, Func>> FUNCS = new LinkedHashMap<>();
  private static boolean loaded;

  /** Register an operation's handler. */
  public static void register(String operation, Handler handler) {
    HANDLERS.put(operation, handler);
  }

  /**
   * Register {@code input.function} dispatch tables. An egypay error thrown by a function becomes
   * {@code {"error": code}}.
   */
  public static void registerFuncs(String operation, Map<String, Func> table) {
    Map<String, Func> m = FUNCS.get(operation);
    if (m == null) {
      Map<String, Func> created = new LinkedHashMap<>();
      FUNCS.put(operation, created);
      m = created;
      HANDLERS.put(
          operation,
          c -> {
            String name = Vectors.str(c.input(), "function");
            Func f = created.get(name);
            if (f == null) {
              throw new IllegalStateException(operation + ": no function `" + name + "`");
            }
            try {
              return f.apply(c.input());
            } catch (EgypayException e) {
              return Json.obj("error", e.codeString());
            }
          });
    }
    m.putAll(table);
  }

  /** Every handler, loading the handler modules once. */
  public static synchronized Map<String, Handler> all() {
    if (!loaded) {
      loaded = true;
      Handlers.registerAll();
    }
    return HANDLERS;
  }

  /** The registered operations, sorted. */
  public static TreeSet<String> operations() {
    return new TreeSet<>(all().keySet());
  }
}
