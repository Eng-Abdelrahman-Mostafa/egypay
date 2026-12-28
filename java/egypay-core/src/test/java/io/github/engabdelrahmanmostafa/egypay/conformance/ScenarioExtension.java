package io.github.engabdelrahmanmostafa.egypay.conformance;

import java.util.List;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;

/** Records a {@link Scenario}'s ids when its test passes. */
public final class ScenarioExtension implements TestWatcher {
  @Override
  public void testSuccessful(ExtensionContext context) {
    context
        .getTestMethod()
        .map(m -> m.getAnnotation(Scenario.class))
        .ifPresent(s -> Report.scenarios(List.of(s.value())));
  }
}
