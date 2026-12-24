package io.github.okeimind.ops.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.iam.OrganizationCredentials;
import io.github.okeimind.iam.operator.OperatorIdentity;
import io.github.okeimind.iam.operator.Operators;
import io.github.okeimind.shared.LocalEnvironmentGuard;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.tenancy.Organizations;
import io.github.okeimind.tenancy.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O perfil {@code ops}: sobe só pela ferramenta, sem servidor web, sem a cadeia de segurança da
 * API, conectado como {@code app_ops}; recusa subir junto de outro perfil de papel, pelos dois
 * pontos de entrada, e recusa outro papel do banco.
 */
@Testcontainers
class OpsProfileIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static OpsToolHarness tool;

  @BeforeAll
  static void migrate() {
    tool = new OpsToolHarness(MigratedPostgres.migrate(POSTGRES));
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal", "validator"})
  void opsToolRefusesToStartWithAnotherRoleProfile(String profile) {
    assertThatThrownBy(
            () -> OpsTool.start(tool.customization().andThen(b -> b.profiles(profile))).close())
        .satisfies(failure ->
            assertThat(root(failure))
                .hasMessage(
                    "Refusing to start: the ops profile does not run together with the "
                        + profile
                        + " profile (active profiles: ops, "
                        + profile
                        + ")."));
  }

  @Test
  void refusalNamesEveryRoleProfileThatCameAlong() {
    assertThatThrownBy(() ->
            OpsTool.start(tool.customization().andThen(b -> b.profiles("worker", "api"))).close())
        .satisfies(failure ->
            assertThat(root(failure))
                .hasMessageContaining("together with the api, worker profiles"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal", "validator"})
  void applicationWithARoleProfileAndTheOpsProfileIsRefused(String profile) {
    SpringApplicationBuilder application =
        new SpringApplicationBuilder(OkeiApplication.class)
            .profiles(profile, "ops")
            .web(WebApplicationType.NONE)
            .properties(TestEnvironments.OUTSIDE_LOCAL_MODE);

    assertThatThrownBy(() -> application.run().close())
        .satisfies(failure ->
            assertThat(root(failure))
                .hasMessageContaining("the ops profile does not run together with the " + profile));
  }

  @Test
  void applicationWithOnlyTheOpsProfileIsRefusedOutsideTheTool() {
    SpringApplicationBuilder application =
        new SpringApplicationBuilder(OkeiApplication.class)
            .profiles("ops")
            .web(WebApplicationType.NONE)
            .properties(TestEnvironments.OUTSIDE_LOCAL_MODE);

    assertThatThrownBy(() -> application.run().close())
        .satisfies(failure ->
            assertThat(root(failure))
                .hasMessageContaining("the ops profile starts only through the operations tool"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal", "app_validator"})
  void opsToolRefusesToConnectAsAnotherDatabaseRole(String role) {
    assertThatThrownBy(() -> OpsTool.start(tool.customization(role)).close())
        .satisfies(failure ->
            assertThat(root(failure))
                .hasMessage(
                    "Refusing to start: the ops profile connects to the database only as app_ops."));
  }

  @Test
  void opsContextHasNoWebServerNoApiSecurityChainAndConnectsAsTheOpsRole() throws Exception {
    try (ConfigurableApplicationContext context = tool.open()) {
      assertThat(context).isNotInstanceOf(WebServerApplicationContext.class);
      assertThat(context.getEnvironment().getActiveProfiles()).containsExactly("ops");
      assertThat(context.getEnvironment().getProperty("okei.role")).isEqualTo("ops");
      for (Class<?> type :
          List.of(
              OpsCommands.class,
              OperatorIdentity.class,
              Operators.class,
              Organizations.class,
              OrganizationCredentials.class,
              TenantContext.class)) {
        assertThat(context.getBeanNamesForType(type)).as(type.getName()).hasSize(1);
      }
      List<String> forbidden =
          Arrays.stream(context.getBeanDefinitionNames())
              .map(name -> beanType(context, name))
              .filter(type ->
                  type.startsWith("io.github.okeimind.api.")
                      || type.startsWith("org.springframework.security.")
                      || type.startsWith("io.github.okeimind.ops.internal.jobs.")
                      || type.startsWith("io.github.okeimind.privacy.")
                      || type.startsWith("io.github.okeimind.files.")
                      || type.startsWith("io.github.okeimind.shared.adapters.")
                      || type.startsWith("org.springframework.boot.tomcat.")
                      || type.equals("io.github.okeimind.iam.ApiKeyAuthenticator")
                      || type.startsWith("io.github.okeimind.iam.internal.KeyAuthenticator")
                      || type.startsWith("io.github.okeimind.WorkerStartup"))
              .toList();
      assertThat(forbidden).isEmpty();
      try (Connection connection = context.getBean(DataSource.class).getConnection();
          Statement statement = connection.createStatement();
          ResultSet result = statement.executeQuery("SELECT current_user")) {
        result.next();
        assertThat(result.getString(1)).isEqualTo("app_ops");
      }
    }
  }

  /**
   * Os limites dos agendamentos de segurança são do {@code worker}. As mesmas propriedades fora do
   * limite, no ambiente em que a ferramenta roda, não a impedem de subir, e ela não publica o
   * instante de conclusão de nenhum controle.
   */
  @Test
  void securityScheduleLimitsOfTheWorkerDoNotReachTheOpsTool() {
    Map<String, Object> outOfRange =
        Map.of(
            "okei.audit.anchor.interval", "P3650D",
            "okei.audit.anchor.conference-interval", "P3650D",
            "okei.audit.verify.gap-limit", "P3650D",
            "okei.keystore.rewrite.retry-interval", "P3650D",
            "okei.keystore.rewrite.lock-timeout", "P3650D",
            "okei.keystore.rewrite.cron", "-",
            "okei.privacy.destruction-verifier.cron", "-");
    try (ConfigurableApplicationContext context =
        new OpsToolHarness(tool.database(), outOfRange).open()) {
      assertThat(LocalEnvironmentGuard.isLocalMode(context.getEnvironment())).isFalse();
      outOfRange.forEach((name, value) ->
          assertThat(context.getEnvironment().getProperty(name)).as(name).isEqualTo(value));
      assertThat(context.getBeansOfType(MeterRegistry.class).values())
          .flatExtracting(MeterRegistry::getMeters)
          .extracting(meter -> meter.getId().getName())
          .noneMatch(name -> name.endsWith(".last.success"));
    }
  }

  /** A causa mais funda, ou a própria falha quando ela não tem causa. */
  private static Throwable root(Throwable failure) {
    Throwable current = failure;
    while (current.getCause() != null && current.getCause() != current) {
      current = current.getCause();
    }
    return current;
  }

  /** No perfil {@code ops}, o log JSON vai para a saída de erro, a partir de {@code WARN}. */
  @Test
  void opsLogGoesToTheErrorOutputFromWarnUp() {
    ch.qos.logback.classic.LoggerContext logging =
        (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
    logging.getStatusManager().clear();
    try (ConfigurableApplicationContext context = OpsTool.start(tool.customization())) {
      // A configuração do perfil não deixa aviso do próprio Logback, que sairia fora do JSON na
      // saída de erro, como o de um appender declarado e não usado.
      assertThat(
              logging.getStatusManager().getCopyOfStatusList().stream()
                  .filter(status ->
                      status.getEffectiveLevel() >= ch.qos.logback.core.status.Status.WARN)
                  .map(ch.qos.logback.core.status.Status::getMessage)
                  .toList())
          .isEmpty();
      ch.qos.logback.classic.Logger root = logging.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
      assertThat(root.getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
      List<String> targets = new java.util.ArrayList<>();
      root.iteratorForAppenders()
          .forEachRemaining(appender -> {
            if (appender instanceof ch.qos.logback.core.ConsoleAppender<?> console) {
              targets.add(console.getTarget());
            }
          });
      assertThat(targets).containsExactly("System.err");
    } finally {
      // Volta o Logback do JVM à configuração dos outros perfis, para os testes seguintes.
      new SpringApplicationBuilder(LoggingReset.class)
          .web(WebApplicationType.NONE)
          .bannerMode(org.springframework.boot.Banner.Mode.OFF)
          .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
          .run()
          .close();
    }
  }

  /** Aplicação vazia, só para o Spring reconfigurar o log sem o perfil {@code ops}. */
  static final class LoggingReset {}

  private static String beanType(ConfigurableApplicationContext context, String name) {
    Class<?> type = context.getType(name);
    return type == null ? "" : Objects.requireNonNull(type.getName());
  }
}
