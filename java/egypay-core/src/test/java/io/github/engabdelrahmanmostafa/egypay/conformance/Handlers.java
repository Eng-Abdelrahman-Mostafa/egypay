package io.github.engabdelrahmanmostafa.egypay.conformance;

import io.github.engabdelrahmanmostafa.egypay.conformance.handlers.CoreHandlers;
import io.github.engabdelrahmanmostafa.egypay.conformance.handlers.DriverVecHandlers;
import io.github.engabdelrahmanmostafa.egypay.conformance.handlers.GatewayHandlers;
import io.github.engabdelrahmanmostafa.egypay.conformance.handlers.MoneyHandlers;
import io.github.engabdelrahmanmostafa.egypay.conformance.handlers.RoutingHandlers;
import io.github.engabdelrahmanmostafa.egypay.conformance.handlers.SchemaHandlers;
import io.github.engabdelrahmanmostafa.egypay.conformance.handlers.SettingsHandlers;

/** Every handler module, registered once. */
final class Handlers {
  private Handlers() {}

  static void registerAll() {
    CoreHandlers.register();
    GatewayHandlers.register();
    MoneyHandlers.register();
    RoutingHandlers.register();
    SchemaHandlers.register();
    SettingsHandlers.register();
    DriverVecHandlers.register();
  }
}
