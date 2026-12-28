package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.engabdelrahmanmostafa.egypay.AdminGate;
import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.security.core.context.SecurityContextHolder;

/** The auto-configuration's conditions and the environment mapping, without a web server. */
class StarterContextTest {
  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  EgypaySecurityAutoConfiguration.class,
                  EgypayAutoConfiguration.class,
                  EgypayHealthAutoConfiguration.class));

  private static String sqlite() {
    return "spring.datasource.url=jdbc:sqlite:target/egypay-context-" + UUID.randomUUID() + ".db";
  }

  @Test
  void withoutADataSourceTheManagerHasNoDatabase() {
    runner.run(
        context -> {
          assertThat(context).hasSingleBean(Egypay.class).hasSingleBean(Payments.class);
          assertThat(context).doesNotHaveBean(Database.class);
          assertThat(context).doesNotHaveBean(OutboxScheduler.class);
          assertThat(context.getBean(Egypay.class).database()).isNull();
        });
  }

  @Test
  void onTheApplicationDataSourceTheTablesAreMigrated() {
    runner
        .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class))
        .withPropertyValues(sqlite(), "egypay.outbox.enabled=false")
        .run(
            context -> {
              Database db = context.getBean(Database.class);
              assertThat(context.getBean(Egypay.class).database()).isSameAs(db);
              assertThat(db.select("SELECT COUNT(*) AS n FROM payment_transactions")).hasSize(1);
              assertThat(context).doesNotHaveBean(OutboxScheduler.class);
            });
  }

  @Test
  void migrationsCanBeLeftToTheApplication() {
    runner
        .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class))
        .withPropertyValues(sqlite(), "egypay.migrate=false")
        .run(
            context -> {
              Database db = context.getBean(Database.class);
              assertThat(
                      io.github.engabdelrahmanmostafa.egypay.migrations.Migrations.hasTable(
                          db, "payment_transactions"))
                  .isFalse();
            });
  }

  @Test
  void propertiesAndEnvironmentVariablesUseEgypayNames() {
    runner
        .withPropertyValues(
            "egypay.default=kashier",
            "egypay.prefix=/pay/",
            "egypay.kashier.merchant-id=MID-1",
            "egypay.app-url=https://shop.example/",
            "egypay.status-route=true")
        .run(
            context -> {
              Egypay e = context.getBean(Egypay.class);
              assertThat(e.config().defaultGateway).isEqualTo("kashier");
              assertThat(e.config().prefix).isEqualTo("pay");
              assertThat(e.config().statusRoute).isTrue();
              assertThat(e.config().appUrl).isEqualTo("https://shop.example");
              assertThat(e.config().driver("kashier").get("merchant_id")).isEqualTo("MID-1");
            });
  }

  @Test
  void environmentVariableNamesAreReadAsTheyAre() {
    StandardEnvironment env = new StandardEnvironment();
    env.getPropertySources()
        .addFirst(
            new MapPropertySource(
                "vars",
                Map.of("EGYPAY_DEFAULT", "fawry", "EGYPAY_FAWRY_MERCHANT_CODE", "MC", "x", "y")));
    assertThat(SpringEnv.of(env).apply("EGYPAY_DEFAULT")).isEqualTo("fawry");
    assertThat(SpringEnv.of(env).apply("EGYPAY_FAWRY_MERCHANT_CODE")).isEqualTo("MC");
    assertThat(SpringEnv.variableOf("egypay.paymob.api-key")).isEqualTo("EGYPAY_PAYMOB_API_KEY");
    assertThat(SpringEnv.variableOf("egypay.app-key")).isEqualTo("APP_KEY");
    assertThat(SpringEnv.variableOf("spring.datasource.url")).isNull();
  }

  @Test
  void aGateBeanOfTheApplicationWins() {
    AdminGate mine = (request, ctx) -> "ops";
    runner
        .withBean(AdminGate.class, () -> mine)
        .run(
            context -> {
              assertThat(context.getBean(Egypay.class).routingAdminGate()).isSameAs(mine);
              assertThat(context).doesNotHaveBean(SpringSecurityAdminGate.class);
            });
  }

  @Test
  void withoutSpringSecurityTheAdminRoutesStayClosed() {
    runner
        .withClassLoader(new FilteredClassLoader(SecurityContextHolder.class))
        .run(
            context -> {
              assertThat(context).doesNotHaveBean(SpringSecurityAdminGate.class);
              assertThat(context.getBean(Egypay.class).routingAdminGate()).isNull();
            });
  }

  @Test
  void theSecurityGateNeedsTheAuthority() {
    SpringSecurityAdminGate gate = new SpringSecurityAdminGate("ROLE_EGYPAY_ADMIN");
    AdminGate.Request request = new AdminGate.Request("GET", "rules.list", "", Map.of());
    try {
      SecurityContextHolder.getContext()
          .setAuthentication(
              org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                  .authenticated(
                      "ops",
                      "x",
                      org.springframework.security.core.authority.AuthorityUtils
                          .createAuthorityList("ROLE_EGYPAY_ADMIN")));
      assertThat(gate.admit(request, Ctx.BACKGROUND)).isEqualTo("ops");
      SecurityContextHolder.getContext()
          .setAuthentication(
              org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                  .authenticated(
                      "someone",
                      "x",
                      org.springframework.security.core.authority.AuthorityUtils
                          .createAuthorityList("ROLE_USER")));
      assertThat(gate.admit(request, Ctx.BACKGROUND)).isNull();
    } finally {
      SecurityContextHolder.clearContext();
    }
    assertThat(gate.admit(request, Ctx.BACKGROUND)).isNull();
  }

  @Test
  void theCommandRunnerRunsACommandAndKeepsItsExitCode() {
    runner
        .withPropertyValues("egypay.command=egypay:drivers", "egypay.command-exit=false")
        .run(
            context -> {
              ByteArrayOutputStream bytes = new ByteArrayOutputStream();
              CommandRunner runner =
                  new CommandRunner(
                      context.getBean(Egypay.class),
                      context.getBean(EgypayProperties.class),
                      context,
                      new PrintStream(bytes, true, StandardCharsets.UTF_8));
              runner.run(new DefaultApplicationArguments());
              assertThat(runner.exitCode()).isZero();
              assertThat(bytes.toString(StandardCharsets.UTF_8)).contains("paymob");
              assertThat(context).hasSingleBean(CommandRunner.class);
            });
  }

  @Test
  void healthReportsAnUnconfiguredDefaultGateway() {
    runner
        .withPropertyValues("egypay.default=paymob")
        .run(
            context -> {
              EgypayHealthIndicator health = context.getBean(EgypayHealthIndicator.class);
              assertThat(health.health().getStatus())
                  .isEqualTo(org.springframework.boot.health.contributor.Status.DOWN);
            });
  }
}
