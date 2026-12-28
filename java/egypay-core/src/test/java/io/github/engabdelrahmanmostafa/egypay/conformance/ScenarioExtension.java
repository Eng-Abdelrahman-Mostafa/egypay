package io.github.engabdelrahmanmostafa.egypay.conformance;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;

/**
 * Records a {@link Scenario}'s ids once its test passed. A parameterized test (one invocation per
 * database engine) proves its scenarios only when every invocation passed: the ids are recorded
 * when the test run ends, for the tests with at least one passing invocation and no failing one.
 */
public final class ScenarioExtension implements TestWatcher {
  private static final ExtensionContext.Namespace NS =
      ExtensionContext.Namespace.create(ScenarioExtension.class);

  /** The outcomes per test method; recorded into the report when the run's root store closes. */
  static final class Tracker implements AutoCloseable {
    private final Map<String, List<String>> passed = new LinkedHashMap<>();
    private final Set<String> failed = new LinkedHashSet<>();

    synchronized void pass(String key, List<String> ids) {
      passed.put(key, ids);
    }

    synchronized void fail(String key) {
      failed.add(key);
    }

    @Override
    public synchronized void close() {
      passed.forEach(
          (key, ids) -> {
            if (!failed.contains(key)) {
              Report.scenarios(ids);
            }
          });
      passed.clear();
    }
  }

  private static Tracker tracker(ExtensionContext context) {
    return context
        .getRoot()
        .getStore(NS)
        .computeIfAbsent(Tracker.class, k -> new Tracker(), Tracker.class);
  }

  private static Optional<String> key(ExtensionContext context) {
    return context
        .getTestMethod()
        .map((Method m) -> m.getDeclaringClass().getName() + "#" + m.getName());
  }

  @Override
  public void testSuccessful(ExtensionContext context) {
    Optional<Scenario> scenario = context.getTestMethod().map(m -> m.getAnnotation(Scenario.class));
    Optional<String> key = key(context);
    if (scenario.isPresent() && key.isPresent()) {
      tracker(context).pass(key.get(), List.of(scenario.get().value()));
    }
  }

  @Override
  public void testFailed(ExtensionContext context, Throwable cause) {
    key(context).ifPresent(k -> tracker(context).fail(k));
  }
}
