package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.DatabaseRoleStartupConfiguration;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.api.ratelimit.RateLimitConfiguration;
import io.github.okeimind.privacy.InMemoryKms;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.privacy.internal.keys.KeyMaintenanceAutoConfiguration;
import io.github.okeimind.privacy.internal.keys.KeysAutoConfiguration;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.TreeMap;
import net.javacrumbs.shedlock.core.LockProvider;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Os prazos de cada pool com a configuração que vai para produção: os arquivos de cada papel e as
 * classes que montam os pools, sobre um servidor de mentira. Os valores esperados ficam escritos
 * aqui, e não lidos da configuração.
 */
class DatabaseTimeoutsConfigTest {

  /**
   * Espera por uma conexão livre, conferência da conexão parada e prazos do driver, como no pool.
   */
  private record Expected(
      long waitMillis, long validationMillis, String connect, String socket, String login) {

    void matches(HikariDataSource pool) {
      Properties driver = pool.getDataSourceProperties();
      assertThat(pool.getConnectionTimeout()).isEqualTo(waitMillis);
      assertThat(pool.getValidationTimeout()).isEqualTo(validationMillis);
      assertThat(driver.get("connectTimeout")).hasToString(connect);
      assertThat(driver.get("socketTimeout")).hasToString(socket);
      assertThat(driver.get("loginTimeout")).hasToString(login);
      assertThat(driver.get("tcpKeepAlive")).hasToString("true");
    }
  }

  private static final Expected RATE_LIMITER = new Expected(250, 250, "1", "1", "1");
  private static final Expected KEYSTORE = new Expected(2_000, 1_000, "2", "5", "3");
  private static final Expected MAINTENANCE = new Expected(5_000, 1_000, "5", "40", "6");

  private static final Map<String, Expected> MAIN =
      Map.of(
          "api", new Expected(2_000, 1_000, "2", "15", "3"),
          "worker", new Expected(5_000, 1_000, "5", "40", "6"),
          "seal", new Expected(5_000, 1_000, "2", "15", "3"),
          "validator", new Expected(2_000, 1_000, "2", "5", "3"),
          "ops", new Expected(10_000, 1_000, "5", "90", "6"));

  /** O papel sobe com os pools dele, e a conferência da subida os aceita. */
  @ParameterizedTest
  @CsvSource({
    "api, main|rate limiter|keystore",
    "worker, main|keystore|keystore maintenance",
    "seal, main|keystore",
    "validator, main",
    "ops, main"
  })
  void everyPoolOfTheRoleHasTheTimeoutsOfTheTable(String role, String names) {
    process(role)
        .run(context -> {
          assertThat(context).hasNotFailed();
          Map<String, HikariDataSource> pools = new TreeMap<>();
          pools.put("main", context.getBean(HikariDataSource.class));
          context
              .getBeansOfType(OwnsRuntimePool.class)
              .values()
              .forEach(owner ->
                  owner.runtimePool().ifPresent(pool -> pools.put(pool.name(), pool.pool())));

          assertThat(pools.keySet()).containsExactlyInAnyOrder(names.split("\\|"));
          pools.forEach((name, pool) -> expected(role, name).matches(pool));
        });
  }

  /** A conferência faz parte da subida: com um prazo desligado, o papel não sobe. */
  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal", "validator", "ops"})
  void roleWithATimeoutTurnedOffDoesNotStart(String role) {
    process(role)
        .withPropertyValues("spring.datasource.hikari.data-source-properties.loginTimeout=0")
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .isInstanceOf(DatabaseTimeoutsRefusedException.class)
              .hasMessageContaining("loginTimeout");
        });
  }

  /** O primeiro comando do guia local sobe sem perfil de papel e conecta como o app_api. */
  @Test
  void localProfileWithoutARoleHasTheTimeoutsOfTheApi() {
    new ApplicationContextRunner()
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withPropertyValues(
            "spring.profiles.active=local",
            "okei.environment=local",
            "OKEI_DB_API_PASSWORD=unused",
            "spring.datasource.url=" + RoleCatalogDriver.PREFIX + "main",
            "spring.datasource.driver-class-name=" + RoleCatalogDriver.class.getName())
        .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class))
        .run(context -> {
          HikariDataSource pool = context.getBean(HikariDataSource.class);
          assertThat(pool.getUsername()).isEqualTo("app_api");
          Objects.requireNonNull(MAIN.get("api")).matches(pool);
        });
  }

  private static Expected expected(String role, String pool) {
    return switch (pool) {
      case "main" -> Objects.requireNonNull(MAIN.get(role));
      case "rate limiter" -> RATE_LIMITER;
      case "keystore" -> KEYSTORE;
      case "keystore maintenance" -> MAINTENANCE;
      default -> throw new IllegalArgumentException(pool);
    };
  }

  /**
   * Todos ficam abaixo do lease padrão do job. Os do worker, com o da reescrita do keystore, que
   * roda dentro dele, cabem no prazo da parada; o do selo cabe no dele.
   */
  @Test
  void socketTimeoutsFitTheLeaseAndTheShutdown() {
    Duration lease = Duration.ofMinutes(5);
    assertThat(MAIN.values()).allSatisfy(pool -> assertThat(socket(pool)).isLessThan(lease));
    assertThat(socket(KEYSTORE)).isLessThan(lease);
    process("worker")
        .run(context ->
            assertThat(shutdown(context.getEnvironment()))
                .isEqualTo(Duration.ofSeconds(60))
                .isGreaterThan(socket(MAIN.get("worker")))
                .isGreaterThan(socket(MAINTENANCE))
                .isGreaterThan(socket(KEYSTORE)));
    process("seal")
        .run(context ->
            assertThat(shutdown(context.getEnvironment()))
                .isGreaterThan(socket(MAIN.get("seal")))
                .isGreaterThan(socket(KEYSTORE)));
  }

  /** Sem a propriedade, vale o padrão do Spring, de 30 s. */
  private static Duration shutdown(Environment environment) {
    return environment.getProperty(
        "spring.lifecycle.timeout-per-shutdown-phase", Duration.class, Duration.ofSeconds(30));
  }

  private static Duration socket(Expected pool) {
    return Duration.ofSeconds(Long.parseLong(pool.socket()));
  }

  /** O operador pode mudar cada prazo pela propriedade do pool. */
  @Test
  void propertyOfThePoolReplacesTheDefault() {
    process("worker")
        .withPropertyValues(
            "spring.datasource.hikari.data-source-properties.socketTimeout=41",
            "okei.keystore.datasource.socket-timeout=6s",
            "okei.keystore.datasource.connection-timeout=3s",
            "okei.keystore.datasource.validation-timeout=2s",
            "okei.keystore.maintenance.validation-timeout=3s",
            "okei.keystore.maintenance.connect-timeout=7s",
            "okei.keystore.maintenance.login-timeout=8s")
        .run(context -> {
          new Expected(5_000, 1_000, "5", "41", "6")
              .matches(context.getBean(HikariDataSource.class));
          context
              .getBeansOfType(OwnsRuntimePool.class)
              .values()
              .forEach(owner -> {
                RuntimePool pool = owner.runtimePool().orElseThrow();
                (pool.name().equals("keystore")
                        ? new Expected(3_000, 2_000, "2", "6", "3")
                        : new Expected(5_000, 3_000, "7", "40", "8"))
                    .matches(pool.pool());
              });
        });
  }

  /** A migração abre com prazo e não tem prazo de socket. */
  @Test
  void migrationsOfTheMainDatabaseHaveOnlyAConnectTimeout() {
    process("validator")
        .run(context -> {
          SimpleDriverDataSource source = new SimpleDriverDataSource();
          FluentConfiguration configuration = Flyway.configure().dataSource(source);

          context.getBean(FlywayConfigurationCustomizer.class).customize(configuration);

          assertThat(source.getConnectionProperties())
              .containsOnly(Map.entry("connectTimeout", "10"), Map.entry("tcpKeepAlive", "true"));
        });
  }

  private static ApplicationContextRunner process(String role) {
    ApplicationContextRunner runner =
        new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withInitializer(context -> durations(context.getEnvironment()))
            .withPropertyValues(
                "spring.profiles.active=" + role,
                "spring.autoconfigure.exclude=",
                "okei.environment=production",
                "okei.database.migration-role=okei_admin",
                "spring.datasource.url=" + RoleCatalogDriver.PREFIX + "main",
                "spring.datasource.driver-class-name=" + RoleCatalogDriver.class.getName(),
                "spring.datasource.username=app_" + role,
                "spring.datasource.password=unused",
                "okei.keystore.maintenance.username=ks_maintainer",
                "okei.keystore.maintenance.password=unused",
                "okei.api.rate-limit.bucket-key=" + TestCursorKeys.generated())
            .withPropertyValues(KeystoreTestSupport.UNUSED_KEYSTORE)
            .withBean(Clock.class, Clock::systemUTC)
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withBean(LockProvider.class, () -> mock(LockProvider.class))
            .withBean(InMemoryKms.class)
            .withConfiguration(
                AutoConfigurations.of(
                    DataSourceAutoConfiguration.class,
                    KeysAutoConfiguration.class,
                    KeyMaintenanceAutoConfiguration.class))
            .withUserConfiguration(DatabaseRoleStartupConfiguration.class);
    return role.equals("api") ? runner.withUserConfiguration(RateLimitConfiguration.class) : runner;
  }

  /** A aplicação lê {@code 2s} como duração; o contexto do teste precisa do mesmo conversor. */
  private static void durations(ConfigurableEnvironment environment) {
    environment.setConversionService(new ApplicationConversionService());
  }
}
