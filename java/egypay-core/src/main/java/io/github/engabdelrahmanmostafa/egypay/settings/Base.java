package io.github.engabdelrahmanmostafa.egypay.settings;

import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;

/** Supplies the configured (environment) config of a gateway name: driver, mode, common options. */
@FunctionalInterface
public interface Base {
  DriverConfig driver(String name);
}
