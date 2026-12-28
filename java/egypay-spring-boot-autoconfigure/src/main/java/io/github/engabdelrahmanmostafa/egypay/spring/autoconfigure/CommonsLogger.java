package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.Logger;
import java.util.Map;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

/** egypay's log through Spring's logging bridge (the category {@code egypay}). */
final class CommonsLogger implements Logger {
  private final Log log = LogFactory.getLog("egypay");

  private static String line(String message, Map<String, ?> attrs) {
    return attrs == null || attrs.isEmpty() ? message : message + " " + attrs;
  }

  @Override
  public void debug(String message, Map<String, ?> attrs) {
    if (log.isDebugEnabled()) {
      log.debug(line(message, attrs));
    }
  }

  @Override
  public void info(String message, Map<String, ?> attrs) {
    if (log.isInfoEnabled()) {
      log.info(line(message, attrs));
    }
  }

  @Override
  public void warn(String message, Map<String, ?> attrs) {
    log.warn(line(message, attrs));
  }

  @Override
  public void error(String message, Map<String, ?> attrs) {
    log.error(line(message, attrs));
  }
}
