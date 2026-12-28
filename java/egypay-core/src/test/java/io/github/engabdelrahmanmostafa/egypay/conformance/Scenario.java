package io.github.engabdelrahmanmostafa.egypay.conformance;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.extension.ExtendWith;

/** The scenario ids a test proves; recorded in the report when the test passes. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
@ExtendWith(ScenarioExtension.class)
public @interface Scenario {
  String[] value();
}
