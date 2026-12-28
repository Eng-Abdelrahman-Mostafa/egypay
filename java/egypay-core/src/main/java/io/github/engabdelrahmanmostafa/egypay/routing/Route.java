package io.github.engabdelrahmanmostafa.egypay.routing;

import java.util.ArrayList;
import java.util.List;

/**
 * The gateways a routed checkout tries, primary first.
 *
 * <pre>
 *   Route route = Route.newRoute("paymob").thenTry("kashier").thenTry("fawry");
 *   route.gateways(); // [paymob, kashier, fawry]
 * </pre>
 *
 * <p>Failover: a routed checkout tries the candidates in order. After a failure it moves on only
 * when the failure proves the provider holds no payment: the gateway was unavailable, the request
 * never left (connection refused, DNS), or the provider explicitly refused it (4xx other than
 * 408/409). A timeout, a server error, an unreadable answer or a connection that broke after
 * sending stops routing: the attempt stays pending and reconciliation asks the provider later,
 * because paying twice is worse than not paying.
 */
public final class Route {
  private final List<String> list;

  private Route(List<String> list) {
    this.list = List.copyOf(list);
  }

  /** An empty route. */
  public static Route empty() {
    return new Route(List.of());
  }

  /** A route through gateways, in order (duplicates and empty names dropped). */
  public static Route newRoute(String... gateways) {
    Route r = empty();
    for (String g : gateways) {
      r = r.thenTry(g);
    }
    return r;
  }

  /** Adds a fallback (ignored when empty or already on the route). */
  public Route thenTry(String gatewayName) {
    if (gatewayName == null || gatewayName.isEmpty() || list.contains(gatewayName)) {
      return this;
    }
    List<String> next = new ArrayList<>(list);
    next.add(gatewayName);
    return new Route(next);
  }

  /** The gateways, primary first. */
  public List<String> gateways() {
    return new ArrayList<>(list);
  }

  /** Whether the route names no gateway. */
  public boolean isEmpty() {
    return list.isEmpty();
  }

  /** An attempt that failed without reaching the provider, so routing moved on. */
  public record SkippedGateway(String gateway, String reason, String reference) {}
}
