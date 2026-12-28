package io.github.engabdelrahmanmostafa.egypay.scenarios;

import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The testing helpers sign every driver's recorded paid webhook so that it settles a payment
 * through the HTTP route (the pipeline scenarios' helper, on SQLite).
 */
class SignedWebhookTest {
  static Stream<Arguments> drivers() {
    return Stream.of(
        Arguments.of("paymob", Map.of()),
        Arguments.of(
            "paymob_legacy", Map.of("integration_ids", "card=4097558", "iframe_id", "830123")),
        Arguments.of("fawry", Map.of()),
        Arguments.of("kashier", Map.of()),
        Arguments.of("geidea", Map.of()),
        Arguments.of("paysky", Map.of("merchant_id", "45374", "terminal_id", "84949616")),
        Arguments.of("opay", Map.of()),
        Arguments.of("fawaterak", Map.of()),
        Arguments.of("paytabs", Map.of("profile_id", "12345")),
        Arguments.of("myfatoorah", Map.of()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("drivers")
  void settles(String driver, Map<String, String> options) {
    Helpers.settles(Engine.SQLITE, driver, options.isEmpty() ? null : options);
  }
}
