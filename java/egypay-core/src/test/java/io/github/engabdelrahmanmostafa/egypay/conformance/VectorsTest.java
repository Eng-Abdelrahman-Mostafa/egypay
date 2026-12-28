package io.github.engabdelrahmanmostafa.egypay.conformance;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/** Every vector case under spec/vectors, one dynamic test each. */
class VectorsTest {
  private static final Set<String> USED = new HashSet<>();
  private static final AtomicBoolean COMPLETE = new AtomicBoolean(true);

  @TestFactory
  Stream<DynamicNode> vectors() {
    Map<String, Registry.Handler> handlers = Registry.all();
    List<DynamicNode> suites = new ArrayList<>();
    for (Vectors.Suite suite : Vectors.loadSuites()) {
      List<DynamicNode> tests = new ArrayList<>();
      for (Vectors.Case c : suite.cases()) {
        USED.add(c.operation());
        tests.add(DynamicTest.dynamicTest(c.id(), () -> run(handlers, c)));
      }
      suites.add(DynamicContainer.dynamicContainer(suite.name(), tests));
    }
    return suites.stream();
  }

  private static void run(Map<String, Registry.Handler> handlers, Vectors.Case c) {
    Registry.Handler h = handlers.get(c.operation());
    if (h == null) {
      COMPLETE.set(false);
      Assumptions.abort("no operation `" + c.operation() + "` in the Java dispatcher");
      return;
    }
    String message;
    try {
      Json actual = h.run(c);
      message = Vectors.diff(actual == null ? Json.NULL : actual, c.expected());
    } catch (Vectors.NotPorted e) {
      COMPLETE.set(false);
      Assumptions.abort(e.getMessage());
      return;
    } catch (Throwable e) {
      StringWriter sw = new StringWriter();
      e.printStackTrace(new PrintWriter(sw));
      message = "threw: " + sw;
    }
    if (!message.isEmpty()) {
      Report.fail(c.id(), message);
      Assertions.fail(message);
    }
    Report.pass(c.id());
  }

  @AfterAll
  static void operations() {
    Map<String, Registry.Handler> handlers = Registry.all();
    if (COMPLETE.get() && handlers.keySet().containsAll(USED)) {
      Report.operations(handlers.keySet());
    }
  }
}
