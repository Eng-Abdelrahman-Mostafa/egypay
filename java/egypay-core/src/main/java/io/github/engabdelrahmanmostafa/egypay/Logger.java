package io.github.engabdelrahmanmostafa.egypay;

import java.util.Map;

/** Where egypay writes what it logs (a no-op logger by default). */
public interface Logger {
  void debug(String message, Map<String, ?> attrs);

  void info(String message, Map<String, ?> attrs);

  void warn(String message, Map<String, ?> attrs);

  void error(String message, Map<String, ?> attrs);

  /** A logger that discards everything. */
  Logger NOOP =
      new Logger() {
        @Override
        public void debug(String message, Map<String, ?> attrs) {}

        @Override
        public void info(String message, Map<String, ?> attrs) {}

        @Override
        public void warn(String message, Map<String, ?> attrs) {}

        @Override
        public void error(String message, Map<String, ?> attrs) {}
      };

  /** A logger writing to a {@link System.Logger} (debug, info, warning, error). */
  static Logger system(System.Logger logger) {
    return new Logger() {
      private void log(System.Logger.Level level, String message, Map<String, ?> attrs) {
        if (logger.isLoggable(level)) {
          logger.log(level, attrs == null || attrs.isEmpty() ? message : message + " " + attrs);
        }
      }

      @Override
      public void debug(String message, Map<String, ?> attrs) {
        log(System.Logger.Level.DEBUG, message, attrs);
      }

      @Override
      public void info(String message, Map<String, ?> attrs) {
        log(System.Logger.Level.INFO, message, attrs);
      }

      @Override
      public void warn(String message, Map<String, ?> attrs) {
        log(System.Logger.Level.WARNING, message, attrs);
      }

      @Override
      public void error(String message, Map<String, ?> attrs) {
        log(System.Logger.Level.ERROR, message, attrs);
      }
    };
  }
}
