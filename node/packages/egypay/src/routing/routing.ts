/**
 * Routing decides which gateways may take a checkout, in which order, and when a failure may move
 * on to the next one.
 *
 * A rule set (RuleSet) of route and constrain rules, layered from central and tenant sources
 * (merge), is evaluated against a checkout's RoutingContext: planFor matches the rules (what is
 * snapshotted on an intent), and refilter turns the plan plus the facts of the moment
 * (GatewayFacts: configured, enabled, circuit state, methods, currencies, limits, rates) into a
 * Decision: the ordered candidates, what was dropped and why, and a trace. evaluate does both.
 * validate and validateJson report the error and warning codes shared with the other ports.
 *
 * Failover: a routed checkout tries the candidates in order. After a failure it moves on only
 * when the failure proves the provider holds no payment: the gateway was unavailable, the request
 * never left (connection refused, DNS), or the provider explicitly refused it (4xx other than
 * 408/409). A timeout, a server error, an unreadable answer or a connection that broke after
 * sending stops routing: the attempt stays pending and reconciliation asks the provider later,
 * because paying twice is worse than not paying.
 */

/**
 * The gateways a routed checkout tries, primary first.
 *
 *   const route = newRoute('paymob').thenTry('kashier').thenTry('fawry');
 *   route.gateways(); // ['paymob', 'kashier', 'fawry']
 */
export class Route {
  private constructor(private readonly list: readonly string[]) {}

  /** An empty route. */
  static empty(): Route {
    return new Route([]);
  }

  /**
   * Adds a fallback (ignored when empty or already on the route). Go's Route.Then: named thenTry
   * so a Route is not a thenable (awaiting one would never settle).
   */
  thenTry(gatewayName: string): Route {
    if (gatewayName === '' || this.list.includes(gatewayName)) return this;
    return new Route([...this.list, gatewayName]);
  }

  /** The gateways, primary first. */
  gateways(): string[] {
    return [...this.list];
  }

  /** Whether the route names no gateway. */
  isEmpty(): boolean {
    return this.list.length === 0;
  }
}

/** A route through gateways, in order (duplicates and empty names dropped). */
export function newRoute(...gateways: string[]): Route {
  let r = Route.empty();
  for (const g of gateways) r = r.thenTry(g);
  return r;
}

/** An attempt that failed without reaching the provider, so routing moved on. */
export interface SkippedGateway {
  gateway: string;
  /** Why it was skipped (unavailable, refused, unreachable). */
  reason: string;
  /** The attempt's reference, when an attempt was stored. */
  reference: string | null;
}
