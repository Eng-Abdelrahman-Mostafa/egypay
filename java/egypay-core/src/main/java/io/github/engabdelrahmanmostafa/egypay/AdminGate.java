package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import java.util.Locale;
import java.util.Map;

/**
 * Admits a routing admin request: the actor's name, or null to answer 403. Without a gate the
 * routing admin routes answer 403 to everyone (unless the ctx already carries an actor a framework
 * authorized, see {@link #withActor}).
 */
@FunctionalInterface
public interface AdminGate {
  String admit(Request request, Ctx ctx);

  /** The ctx value key of an actor a framework already authorized. */
  String ACTOR_KEY = "egypay.routing.adminActor";

  /**
   * What the gate sees of a request: the HTTP method, the action (simulate, validate, rules.list or
   * rules.put), the tenant in the URL ("" for the central application) and the headers (names
   * lower-cased).
   */
  record Request(String method, String action, String tenant, Map<String, String> headers) {
    /** A header's value ("" when absent). */
    public String header(String name) {
      String v = headers.get(name.toLowerCase(Locale.ROOT));
      return v == null ? "" : v;
    }
  }

  /**
   * ctx carrying the routing admin actor a framework already authorized (its user's name): the
   * admin routes admit a request whose ctx carries one without asking the gate.
   */
  static Ctx withActor(Ctx ctx, String actor) {
    return ctx.withValue(ACTOR_KEY, actor);
  }

  /** The routing admin actor ctx carries (null when none). */
  static String actor(Ctx ctx) {
    return ctx.value(ACTOR_KEY) instanceof String s && !s.isEmpty() ? s : null;
  }
}
