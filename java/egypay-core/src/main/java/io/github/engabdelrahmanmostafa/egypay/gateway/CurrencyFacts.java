package io.github.engabdelrahmanmostafa.egypay.gateway;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a provider documents about currencies: the currencies it takes (null: not stated),
 * documented minimums and granularity per currency (minor units), and methods restricted to some
 * currencies.
 */
public record CurrencyFacts(
    List<String> currencies,
    Map<String, Long> minimums,
    Map<String, Long> granularity,
    Map<String, List<String>> methodCurrencies) {

  /** Facts listing these currencies (none: not stated). */
  public static CurrencyFacts of(String... currencies) {
    return new CurrencyFacts(
        currencies.length == 0 ? null : List.of(currencies),
        new LinkedHashMap<>(),
        new LinkedHashMap<>(),
        new LinkedHashMap<>());
  }

  /** With a documented minimum. */
  public CurrencyFacts minimum(String currency, long minor) {
    minimums.put(currency, minor);
    return this;
  }

  /** With a granularity step. */
  public CurrencyFacts step(String currency, long minor) {
    granularity.put(currency, minor);
    return this;
  }

  /** With a method restricted to some currencies. */
  public CurrencyFacts methodCurrencies(String method, String... currencies) {
    methodCurrencies.put(method, Arrays.asList(currencies));
    return this;
  }
}
