package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;

/**
 * egypay's {@code EGYPAY_*} variables read from the Spring environment: environment variables as
 * they are, and {@code egypay.*} properties under the variable they stand for ({@code
 * egypay.paymob.api-key} is {@code EGYPAY_PAYMOB_API_KEY}). Where both are set, Spring's property
 * source order decides (command-line arguments, then system properties, then environment variables,
 * then application properties). {@code APP_URL} and {@code APP_KEY} also come from {@code
 * egypay.app-url} and {@code egypay.app-key}.
 */
public final class SpringEnv {
  private SpringEnv() {}

  /** The variable an egypay.* property name stands for (null when it is not one). */
  public static String variableOf(String property) {
    String lower = property.toLowerCase(Locale.ROOT);
    if (!lower.startsWith("egypay.") || lower.length() == "egypay.".length()) {
      return null;
    }
    String rest = property.substring("egypay.".length());
    StringBuilder out = new StringBuilder("EGYPAY_");
    for (int i = 0; i < rest.length(); i++) {
      char ch = rest.charAt(i);
      out.append(ch == '.' || ch == '-' ? '_' : Character.toUpperCase(ch));
    }
    String name = out.toString();
    return switch (name) {
      case "EGYPAY_APP_URL" -> "APP_URL";
      case "EGYPAY_APP_KEY" -> "APP_KEY";
      default -> name;
    };
  }

  /** The variables env holds, as a lookup (unset and empty values are absent). */
  public static Function<String, String> of(Environment env) {
    Map<String, String> names = new HashMap<>();
    if (env instanceof ConfigurableEnvironment ce) {
      // Highest-precedence sources come first: the first name found for a variable wins.
      for (PropertySource<?> source : ce.getPropertySources()) {
        if (!(source instanceof EnumerablePropertySource<?> e)) {
          continue;
        }
        for (String name : e.getPropertyNames()) {
          String variable =
              name.startsWith("EGYPAY_") || name.equals("APP_URL") || name.equals("APP_KEY")
                  ? name
                  : variableOf(name);
          if (variable != null) {
            names.putIfAbsent(variable, name);
          }
        }
      }
    }
    return variable -> {
      String name = names.get(variable);
      String value;
      try {
        value = env.getProperty(name != null ? name : variable);
      } catch (RuntimeException unresolvable) {
        value = null;
      }
      return value == null || value.isEmpty() ? null : value;
    };
  }
}
