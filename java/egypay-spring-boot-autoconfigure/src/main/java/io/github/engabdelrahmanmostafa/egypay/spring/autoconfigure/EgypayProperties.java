package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The starter's own settings under {@code egypay.*}.
 *
 * <p>egypay's configuration itself (the default gateway, the drivers and their credentials, the
 * route prefix, the routing rules, FX…) is read from the Spring environment with the same names as
 * every other egypay implementation: {@code EGYPAY_PAYMOB_API_KEY} as an environment variable, or
 * {@code egypay.paymob.api-key} in {@code application.properties} (each {@code egypay.*} property
 * stands for the {@code EGYPAY_*} variable with dots and dashes turned into underscores). Those
 * keys are documented in the configuration metadata; this class holds what only the Spring
 * integration reads.
 */
@ConfigurationProperties("egypay")
public class EgypayProperties {
  /** Run egypay's migrations on the application's DataSource at startup. */
  private boolean migrate = true;

  /** The authority the default routing admin gate requires (with Spring Security). */
  private String adminAuthority = "ROLE_EGYPAY_ADMIN";

  /** The console command to run instead of serving (for example egypay:reconcile). */
  private String command;

  /** The command's arguments, separated by spaces. */
  private String args;

  /** Exit the application with the command's exit code once it ran. */
  private boolean commandExit = true;

  private final Outbox outbox = new Outbox();
  private final Security security = new Security();
  private final Events events = new Events();

  public boolean isMigrate() {
    return migrate;
  }

  public void setMigrate(boolean migrate) {
    this.migrate = migrate;
  }

  public String getAdminAuthority() {
    return adminAuthority;
  }

  public void setAdminAuthority(String adminAuthority) {
    this.adminAuthority = adminAuthority;
  }

  public String getCommand() {
    return command;
  }

  public void setCommand(String command) {
    this.command = command;
  }

  public String getArgs() {
    return args;
  }

  public void setArgs(String args) {
    this.args = args;
  }

  public boolean isCommandExit() {
    return commandExit;
  }

  public void setCommandExit(boolean commandExit) {
    this.commandExit = commandExit;
  }

  public Outbox getOutbox() {
    return outbox;
  }

  public Security getSecurity() {
    return security;
  }

  public Events getEvents() {
    return events;
  }

  /** The scheduled delivery of payment events whose first delivery failed. */
  public static class Outbox {
    /** Deliver pending outbox rows on a schedule. */
    private boolean enabled = true;

    /** How often the outbox is delivered. */
    private Duration interval = Duration.ofMinutes(1);

    /** How long a row stays untouched before the schedule retries it. */
    private Duration olderThan = Duration.ofMinutes(1);

    /** The most rows one run delivers per owner. */
    private int limit = 500;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public Duration getInterval() {
      return interval;
    }

    public void setInterval(Duration interval) {
      this.interval = interval;
    }

    public Duration getOlderThan() {
      return olderThan;
    }

    public void setOlderThan(Duration olderThan) {
      this.olderThan = olderThan;
    }

    public int getLimit() {
      return limit;
    }

    public void setLimit(int limit) {
      this.limit = limit;
    }
  }

  /** The Spring Security integration. */
  public static class Security {
    /**
     * Leave the provider-facing routes (webhooks, callback, return, transaction status) out of
     * Spring Security's filter chain, so providers reach them without a session or a CSRF token.
     */
    private boolean ignoreProviderRoutes = true;

    public boolean isIgnoreProviderRoutes() {
      return ignoreProviderRoutes;
    }

    public void setIgnoreProviderRoutes(boolean ignoreProviderRoutes) {
      this.ignoreProviderRoutes = ignoreProviderRoutes;
    }
  }

  /** How egypay's events reach the application. */
  public static class Events {
    /** Publish every egypay event as a Spring application event. */
    private boolean publish = true;

    /** Event names never published (PaymentSucceeded, WebhookReceived…). */
    private List<String> exclude = new ArrayList<>();

    public boolean isPublish() {
      return publish;
    }

    public void setPublish(boolean publish) {
      this.publish = publish;
    }

    public List<String> getExclude() {
      return exclude;
    }

    public void setExclude(List<String> exclude) {
      this.exclude = exclude;
    }
  }
}
