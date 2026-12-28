package io.github.engabdelrahmanmostafa.egypay.fx;

import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;

/**
 * An exchange rate: {@code rate / per} units of {@code to} per unit of {@code from}, as exact
 * decimal strings. {@code on} is the day the rate applies to (YYYY-MM-DD) or null when unknown;
 * {@code provider} is where it came from (static, a provider name).
 */
public record Rate(String from, String to, String rate, String per, String on, String provider)
    implements JsonEncodable {

  /**
   * rate units of to per per units of from (provider "static"); invalid_rate when not positive
   * decimals.
   */
  public static Rate of(String from, String to, String rate, String per) {
    Rate r = new Rate(from, to, rate, per, null, "static");
    Fx.ratio(r);
    return r;
  }

  /** The identity rate of a currency. */
  public static Rate identity(String currency) {
    return new Rate(currency, currency, "1", "1", null, "identity");
  }

  /** The same rate the other way round (exact: rate and per swap). */
  public Rate inverse() {
    return new Rate(to, from, per, rate, on, provider);
  }

  public Rate withProvider(String p) {
    return new Rate(from, to, rate, per, on, p);
  }

  public Rate withDay(String day) {
    return new Rate(from, to, rate, per, day, provider);
  }

  /**
   * A rate from its JSON form ({@code on} and {@code provider} optional); currencies are validated.
   */
  public static Rate fromJson(Json value) {
    Json.Obj v = value instanceof Json.Obj o ? o : Json.obj();
    String from = v.string("from") != null ? Money.parseCurrency(v.string("from")) : "";
    String to = v.string("to") != null ? Money.parseCurrency(v.string("to")) : "";
    return new Rate(
        from,
        to,
        v.string("rate", ""),
        v.string("per", ""),
        v.string("on"),
        v.string("provider", ""));
  }

  /** The JSON form; {@code on} is left out when unknown. */
  @Override
  public Json toJson() {
    Json.Obj o = Json.obj("from", from, "to", to, "rate", rate, "per", per);
    if (on != null) {
      o.put("on", on);
    }
    o.put("provider", provider);
    return o;
  }
}
