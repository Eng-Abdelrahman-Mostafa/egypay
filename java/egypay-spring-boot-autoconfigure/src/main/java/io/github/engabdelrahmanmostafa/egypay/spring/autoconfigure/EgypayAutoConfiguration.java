package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.AdminGate;
import io.github.engabdelrahmanmostafa.egypay.Commands;
import io.github.engabdelrahmanmostafa.egypay.Config;
import io.github.engabdelrahmanmostafa.egypay.CredentialsResolver;
import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.EventDispatcher;
import io.github.engabdelrahmanmostafa.egypay.JobDispatcher;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.TenantResolver;
import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.gateway.KeyStore;
import io.github.engabdelrahmanmostafa.egypay.migrations.Migrations;
import io.github.engabdelrahmanmostafa.egypay.settings.Crypt;
import java.util.HashSet;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * egypay in a Spring Boot application: the configuration read from the environment, the {@link
 * Egypay} manager on the application's DataSource (joining Spring-managed transactions), {@link
 * Payments}, the migrations at startup, the events as Spring application events, the scheduled
 * outbox and the console command runner.
 */
@AutoConfiguration(
    afterName = {
      "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
      "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
      "org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration",
      // Spring Boot 3.5's names of the same auto-configurations.
      "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
      "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration",
      "org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration"
    })
@EnableConfigurationProperties(EgypayProperties.class)
public class EgypayAutoConfiguration {

  /** egypay's configuration: the EGYPAY_* variables and egypay.* properties. */
  @Bean
  @ConditionalOnMissingBean
  public Config egypayConfig(Environment environment) {
    return Config.fromEnv(SpringEnv.of(environment));
  }

  /** egypay's tables on the application's DataSource. */
  @Configuration(proxyBeanMethods = false)
  @ConditionalOnClass(DataSource.class)
  @ConditionalOnSingleCandidate(DataSource.class)
  static class DatabaseConfiguration {
    @Bean
    @ConditionalOnMissingBean
    Database egypayDatabase(DataSource dataSource) {
      return new Database(dataSource);
    }

    /** Join Spring-managed transactions (spring-jdbc on the classpath). */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.jdbc.datasource.ConnectionHolder")
    static class SpringTransactionsConfiguration {
      @Bean
      @ConditionalOnMissingBean
      SpringTransactions egypaySpringTransactions(Database database, DataSource dataSource) {
        return new SpringTransactions(database, dataSource);
      }
    }
  }

  /** The manager. */
  @Bean
  @ConditionalOnMissingBean
  public Egypay egypay(
      Config config,
      EgypayProperties properties,
      Environment environment,
      ApplicationEventPublisher publisher,
      ObjectProvider<Database> database,
      ObjectProvider<SpringTransactions> transactions,
      ObjectProvider<TenantResolver> tenancy,
      ObjectProvider<CredentialsResolver> credentials,
      ObjectProvider<AdminGate> gate,
      ObjectProvider<JobDispatcher> queue,
      ObjectProvider<KeyStore> keys,
      ObjectProvider<EventDispatcher> dispatchers,
      ObjectProvider<EgypayCustomizer> customizers) {
    Egypay e = new Egypay(config);
    e.setLogger(new CommonsLogger());
    Database db = database.getIfAvailable();
    if (db != null) {
      transactions.getIfAvailable();
      e.setDatabase(db);
    }
    e.setEvents(
        new SpringEvents(
            dispatchers.orderedStream().toList(),
            publisher,
            properties.getEvents().isPublish(),
            new HashSet<>(properties.getEvents().getExclude())));
    tenancy.ifAvailable(e::setTenancy);
    credentials.ifAvailable(e::resolveCredentialsWith);
    gate.ifAvailable(e::setRoutingAdminGate);
    queue.ifAvailable(e::setQueue);
    keys.ifAvailable(e::setKeyStore);
    Function<String, String> env = SpringEnv.of(environment);
    if (env.apply("APP_KEY") != null) {
      e.setEncrypter(Crypt.fromEnv(env));
    }
    customizers.orderedStream().forEach(c -> c.customize(e));
    if (db != null && properties.isMigrate()) {
      Migrations.migrate(db, Migrations.allMigrations());
    }
    return e;
  }

  /** The payment service (the current owner's records). */
  @Bean
  @ConditionalOnMissingBean
  public Payments egypayPayments(Egypay egypay) {
    return egypay.payments();
  }

  /** egypay's console commands. */
  @Bean
  @ConditionalOnMissingBean
  public Commands egypayCommands(Egypay egypay) {
    return egypay.commands();
  }

  /** Delivers the outbox on a schedule. */
  @Bean
  @ConditionalOnMissingBean
  @ConditionalOnBean(Database.class)
  @ConditionalOnProperty(name = "egypay.outbox.enabled", matchIfMissing = true)
  public OutboxScheduler egypayOutboxScheduler(Egypay egypay, EgypayProperties properties) {
    EgypayProperties.Outbox o = properties.getOutbox();
    return new OutboxScheduler(egypay, o.getInterval(), o.getOlderThan(), o.getLimit());
  }

  /** Runs --egypay.command=NAME at startup. */
  @Bean
  @ConditionalOnMissingBean
  @ConditionalOnProperty(name = "egypay.command")
  public CommandRunner egypayCommandRunner(
      Egypay egypay, EgypayProperties properties, ApplicationContext context) {
    return new CommandRunner(egypay, properties, context, System.out);
  }
}
