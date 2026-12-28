package io.github.engabdelrahmanmostafa.egypay.gateway;

import java.util.ArrayList;
import java.util.List;

/** The keys a driver reads ({@code EGYPAY_<GATEWAY>_<KEY>}): secrets, options, required ones. */
public record ConfigKeys(List<String> secrets, List<String> options, List<String> required) {

  /** Options every gateway reads besides its own. */
  public static final List<String> COMMON_OPTIONS =
      List.of(
          "enabled",
          "methods",
          "currencies",
          "min_minor",
          "max_minor",
          "amount_policy",
          "label",
          "logo");

  /** The required keys a config lacks. */
  public List<String> missing(DriverConfig config) {
    List<String> out = new ArrayList<>();
    for (String key : required) {
      if (secrets.contains(key)) {
        if (config.secretOrNull(key) == null) {
          out.add(key);
        }
      } else if (config.get(key) == null) {
        out.add(key);
      }
    }
    return out;
  }
}
