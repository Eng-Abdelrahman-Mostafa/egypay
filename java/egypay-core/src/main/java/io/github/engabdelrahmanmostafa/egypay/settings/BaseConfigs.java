package io.github.engabdelrahmanmostafa.egypay.settings;

import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A Base from fixed configs by name; a name without one is a bare sandbox config of that driver.
 */
public final class BaseConfigs implements Base {
  private final Map<String, DriverConfig> configs;

  public BaseConfigs() {
    this(Map.of());
  }

  public BaseConfigs(Map<String, DriverConfig> configs) {
    this.configs = new LinkedHashMap<>(configs);
  }

  @Override
  public DriverConfig driver(String name) {
    DriverConfig c = configs.get(name);
    return c != null ? c.copy() : new DriverConfig(name);
  }
}
