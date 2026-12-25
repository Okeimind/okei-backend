package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.cli.OpsToolHarness;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.shared.DatabaseRoleRefusedException;
import io.github.okeimind.shared.DatabaseRoleStartupCheck;
import io.github.okeimind.shared.adapters.worm.CompliantWormConfiguration;
import io.github.okeimind.shared.outbound.TestOutbound;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Cada processo sobe inteiro, fora do modo local, com o papel dele no PostgreSQL, depois de as duas
 * cadeias de migrações aplicadas. O administrador do banco faz a concessão a mais com {@code GRANT}
 * ou {@code ALTER ROLE}, e o processo recusa a subida nomeando o papel e o que ele tem a mais.
 */
@Testcontainers
class RoleMembershipStartupIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  private static final Map<String, String> MAIN_ROLES =
      Map.of(
          "api", "app_api",
          "worker", "app_worker",
          "seal", "app_seal",
          "validator", "app_validator",
          "ops", "app_ops");

  private static MigratedPostgres database;
  private static KeystorePostgres keystore;

  /** Comandos que desfazem as concessões do teste, do último ao primeiro. */
  private final List<Runnable> undo = new ArrayList<>();

  @BeforeAll
  static void migrate() {
    database = MigratedPostgres.migrate(POSTGRES);
    keystore = KeystorePostgres.migrate(KEYSTORE);
  }

  @AfterEach
  void undoTheGrants() {
    undo.reversed().forEach(Runnable::run);
  }

  // Concessões do administrador

  private static void inMain(String sql) {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(sql);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private void main(String sql, String reverse) {
    inMain(sql);
    undo.add(() -> inMain(reverse));
  }

  private void keystore(String sql, String reverse) {
    keystore.executeAsAdmin(sql);
    undo.add(() -> keystore.executeAsAdmin(reverse));
  }

  private void grant(String granted, String member) {
    String sql = "GRANT " + granted + " TO " + member;
    String reverse = "REVOKE " + granted + " FROM " + member;
    if (member.startsWith("ks_")) {
      keystore(sql, reverse);
    } else {
      main(sql, reverse);
    }
  }

  // Os processos

  private static ConfigurableApplicationContext start(String process, String... extra)
      throws SQLException {
    return start(process, List.of(process), MAIN_ROLES.get(process), extra);
  }

  private static ConfigurableApplicationContext start(
      String process, List<String> profiles, String role, String... extra) throws SQLException {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("okei.environment", "production");
    properties.put("okei.database.migration-role", "okei_admin");
    if (process.equals("ops")) {
      put(properties, extra);
      return new OpsToolHarness(database, properties).open();
    }
    properties.put("server.port", "0");
    properties.put("server.address", "127.0.0.1");
    properties.put("spring.autoconfigure.exclude", "");
    properties.put("spring.flyway.enabled", "false");
    properties.put("spring.datasource.url", POSTGRES.getJdbcUrl());
    properties.put("spring.datasource.username", role);
    properties.put(
        "spring.datasource.password",
        role.equals(POSTGRES.getUsername()) ? POSTGRES.getPassword() : database.passwordOf(role));
    properties.put("spring.datasource.hikari.maximum-pool-size", "2");
    if (!process.equals("validator")) {
      properties.put("okei.keystore.migration-role", "okei_keystore_admin");
      properties.put("okei.keystore.datasource.url", keystore.jdbcUrl());
      properties.put("okei.keystore.datasource.username", "ks_app");
      properties.put("okei.keystore.datasource.password", keystore.passwordOf("ks_app"));
    }
    SpringApplicationBuilder application = new SpringApplicationBuilder(OkeiApplication.class);
    if (!process.equals("validator")) {
      application.initializers(KeystoreTestSupport.inMemoryKms());
    }
    switch (process) {
      case "api" -> {
        properties.put(HmacKeys.CURSOR_KEY, TestCursorKeys.generated());
        properties.put(HmacKeys.BUCKET_KEY, TestCursorKeys.generated());
      }
      case "worker" -> {
        application.sources(CompliantWormConfiguration.class);
        application.initializers(TestOutbound.fixedLookup());
        ProfilesHealthTest.registerTsa((name, value) -> properties.put(name, value.get()));
        properties.put("okei.worm.minimum-retention", "P3650D");
        properties.put("okei.jobs.poll-interval", "1h");
        properties.put("okei.keystore.maintenance.username", "ks_maintainer");
        properties.put("okei.keystore.maintenance.password", keystore.passwordOf("ks_maintainer"));
      }
      case "seal" -> {
        application.initializers(TestOutbound.fixedLookup());
        ProfilesHealthTest.registerTsa((name, value) -> properties.put(name, value.get()));
      }
      default -> {}
    }
    put(properties, extra);
    return application
        .profiles(profiles.toArray(String[]::new))
        .run(
            properties.entrySet().stream()
                .map(property -> "--" + property.getKey() + "=" + property.getValue())
                .toArray(String[]::new));
  }

  private static void put(Map<String, Object> properties, String... extra) {
    for (String property : extra) {
      int equals = property.indexOf('=');
      properties.put(property.substring(0, equals), property.substring(equals + 1));
    }
  }

  @FunctionalInterface
  private interface Startup {
    ConfigurableApplicationContext run() throws SQLException;
  }

  private static void assertStarts(Startup startup) throws SQLException {
    try (ConfigurableApplicationContext context = startup.run()) {
      assertThat(context.isRunning()).isTrue();
      assertThat(context.getBeansOfType(DatabaseRoleStartupCheck.class)).hasSize(1);
    }
  }

  /** A recusa da conferência: a mensagem dela, sem o prefixo. */
  private static String refusalOf(Startup startup) throws SQLException {
    @Nullable Throwable failure = null;
    try {
      startup.run().close();
    } catch (RuntimeException e) {
      failure = e;
    }
    assertThat(failure).as("the process must not start").isNotNull();
    Throwable root = failure;
    while (root.getCause() != null) {
      root = root.getCause();
    }
    assertThat(root).isInstanceOf(DatabaseRoleRefusedException.class);
    assertThat(root.getMessage())
        .startsWith("Refusing to start: ")
        .doesNotContain("jdbc:", "localhost", database.passwordOf("app_api"));
    return root.getMessage().substring("Refusing to start: ".length());
  }

  /** O {@code ops} não tem servidor web; nos outros, o health com os bancos de verdade é UP. */
  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal", "validator", "ops"})
  void processStartsWithTheRolesAsTheMigrationsLeaveThem(String process) throws Exception {
    if (process.equals("ops")) {
      assertStarts(() -> start(process));
      return;
    }
    try (ConfigurableApplicationContext context = start(process);
        HttpClient http = HttpClient.newHttpClient()) {
      HttpResponse<String> health =
          http.send(
              HttpRequest.newBuilder(
                      URI.create(
                          "http://127.0.0.1:"
                              + context.getEnvironment().getProperty("local.server.port")
                              + "/actuator/health"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertThat(health.statusCode()).isEqualTo(200);
      assertThat(health.body()).contains("\"status\":\"UP\"");
    }
  }

  // Filiação a mais, dada depois das migrações

  @ParameterizedTest(name = "{0}: {2} em {1}")
  @CsvSource({
    "api, app_migrator, app_api",
    "worker, app_bootstrap, app_worker",
    "seal, app_migrator, app_seal",
    "validator, app_queue, app_validator",
    "ops, app_migrator, app_ops",
    "api, ks_migrator, ks_app",
    "worker, ks_migrator, ks_app",
    "seal, ks_migrator, ks_app",
    "worker, pg_monitor, ks_maintainer"
  })
  void membershipGrantedAfterTheMigrationsStopsTheProcess(
      String process, String granted, String member) throws SQLException {
    grant(granted, member);

    assertThat(refusalOf(() -> start(process)))
        .isEqualTo(
            "role "
                + member
                + " is a member of "
                + granted
                + ". Revoke the membership and start again.");
  }

  /** O papel concedido não é membro de nada nem tem privilégio. A filiação direta já conta. */
  @ParameterizedTest
  @ValueSource(strings = {"", " WITH INHERIT FALSE, SET FALSE", " WITH ADMIN TRUE, SET FALSE"})
  void membershipInAnEmptyRoleStopsTheProcessWithAnyOption(String options) throws SQLException {
    main("CREATE ROLE empty_role NOLOGIN", "DROP ROLE empty_role");
    main("GRANT empty_role TO app_api" + options, "REVOKE empty_role FROM app_api");

    assertThat(refusalOf(() -> start("api"))).startsWith("role app_api is a member of empty_role.");
  }

  @ParameterizedTest
  @CsvSource({"app_api, worker, api", "app_worker, api, worker"})
  void processOnlyChecksTheMembershipsOfItsOwnRole(String member, String other, String own)
      throws SQLException {
    grant("pg_monitor", member);

    assertStarts(() -> start(other));
    assertThat(refusalOf(() -> start(own)))
        .startsWith("role " + member + " is a member of pg_monitor.");
  }

  /** A ferramenta de operação mostra o motivo a quem a rodou. */
  @Test
  void opsToolPrintsTheRefusal() {
    grant("app_migrator", "app_ops");

    OpsToolHarness.Run run =
        new OpsToolHarness(database)
            .run("register-operator", "--bootstrap", "--name", "Operadora da recusa");

    assertThat(run.exit()).isNotZero();
    assertThat(run.out()).isEmpty();
    assertThat(run.err())
        .contains(
            "erro: startup_failed (Refusing to start: role app_ops is a member of app_migrator.");
  }

  // Exclusão de configuração automática pela linha de comando

  private static final String DATABASE =
      "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration";
  private static final String FLYWAY =
      "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration";
  private static final String KEYS =
      "io.github.okeimind.privacy.internal.keys.KeysAutoConfiguration";
  private static final String WORM =
      "io.github.okeimind.shared.adapters.worm.S3WormAutoConfiguration";

  /** O keystore e a única configuração que o exige: sem as duas, o processo sobe sem o pool. */
  private static final String KEYSTORE_AND_ITS_USER =
      KEYS + ",io.github.okeimind.privacy.internal.crypto.CryptoAutoConfiguration";

  /** Uma exclusão do banco, uma do keystore e uma da WORM. */
  static Stream<Arguments> exclusions() {
    return Stream.of("api", "worker", "seal", "validator", "ops")
        .flatMap(process ->
            Stream.of(process.equals("ops") ? FLYWAY : DATABASE, KEYSTORE_AND_ITS_USER, WORM)
                .map(excluded -> Arguments.of(process, excluded)));
  }

  /**
   * Sem a filiação a mais, o processo sobe com a exclusão: na outra subida, quem o recusa é a
   * conferência. O {@code worker} sem o banco ou sem o keystore já é recusado pela conferência da
   * WORM, com outra mensagem, e a do papel vem antes.
   */
  @ParameterizedTest(name = "{0} sem {1}")
  @MethodSource("exclusions")
  void exclusionOfAnAutoConfigurationDoesNotTurnTheCheckOff(String process, String excluded)
      throws SQLException {
    String exclusion = "spring.autoconfigure.exclude=" + excluded;
    if (process.equals("worker") && !excluded.equals(WORM)) {
      assertThatThrownBy(() -> start(process, exclusion).close())
          .hasMessageStartingWith("Refusing to start: the worker profile needs ");
    } else {
      assertStarts(() -> start(process, exclusion));
    }

    grant("pg_monitor", MAIN_ROLES.get(process));

    assertThat(refusalOf(() -> start(process, exclusion)))
        .startsWith("role " + MAIN_ROLES.get(process) + " is a member of pg_monitor.");
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal"})
  void keystoreRoleIsCheckedWithTheKeystoreConfigurationExcluded(String process)
      throws SQLException {
    grant("pg_monitor", "ks_app");

    assertThat(
            refusalOf(
                () -> start(process, "spring.autoconfigure.exclude=" + KEYSTORE_AND_ITS_USER)))
        .startsWith("role ks_app is a member of pg_monitor.");
  }

  /** Aqui falta um bean ao processo, e ele não sobe nem com os papéis em ordem. */
  @ParameterizedTest
  @CsvSource({"api, " + KEYS, "worker, " + KEYS, "seal, " + KEYS, "ops, " + DATABASE})
  void processWithoutARequiredConfigurationDoesNotStartAtAll(String process, String excluded) {
    assertThatThrownBy(() -> start(process, "spring.autoconfigure.exclude=" + excluded).close())
        .hasRootCauseInstanceOf(NoSuchBeanDefinitionException.class);
  }

  // Atributos

  @ParameterizedTest
  @ValueSource(strings = {"SUPERUSER", "BYPASSRLS", "REPLICATION", "CREATEROLE", "CREATEDB"})
  void attributeGivenAfterTheMigrationsStopsTheProcess(String attribute) throws SQLException {
    main("ALTER ROLE app_api " + attribute, "ALTER ROLE app_api NO" + attribute);

    assertThat(refusalOf(() -> start("api")))
        .isEqualTo(
            "role app_api has the attribute "
                + attribute
                + ". Remove it with ALTER ROLE and start again.");
  }

  // Membros dos papéis donos

  @ParameterizedTest
  @ValueSource(strings = {"app_migrator", "app_bootstrap", "app_queue"})
  void runtimeRoleOfAnotherProcessInAnOwnerRoleStopsTheProcess(String owner) throws SQLException {
    grant(owner, "app_worker");

    assertThat(refusalOf(() -> start("api")))
        .startsWith("owner role " + owner + " has the member app_worker.")
        .contains("okei.database.migration-role")
        .doesNotContain("okei_admin");
  }

  @Test
  void secondLoginRoleInAnOwnerRoleStopsTheProcess() throws SQLException {
    main("CREATE ROLE intruder LOGIN", "DROP ROLE intruder");
    grant("app_queue", "intruder");
    keystore("CREATE ROLE intruder LOGIN", "DROP ROLE intruder");
    keystore("GRANT ks_migrator TO intruder", "REVOKE ks_migrator FROM intruder");

    for (String process : List.of("api", "validator", "ops")) {
      assertThat(refusalOf(() -> start(process)))
          .as(process)
          .startsWith("owner role app_queue has the member intruder.");
    }
    inMain("REVOKE app_queue FROM intruder");
    assertThat(refusalOf(() -> start("api")))
        .startsWith("owner role ks_migrator has the member intruder.")
        .contains("okei.keystore.migration-role");
  }

  @Test
  void administratorOfThePropertyIsTheOnlyOneAccepted() throws SQLException {
    assertThat(
            refusalOf(
                () -> start("validator", "okei.database.migration-role=another_administrator")))
        .startsWith("owner role app_bootstrap has the member okei_admin.");
    assertThat(refusalOf(() -> start("validator", "okei.database.migration-role=")))
        .startsWith("okei.database.migration-role is required outside the local mode.");
    assertThat(refusalOf(() -> start("ops", "okei.database.migration-role=")))
        .startsWith("okei.database.migration-role is required outside the local mode.");
  }

  // Papel fora da lista e modo local

  @Test
  void administratorAsTheConnectionRoleIsRefusedOutsideTheLocalMode() throws SQLException {
    assertThat(refusalOf(() -> start("validator", List.of("validator"), "okei_admin")))
        .startsWith("role okei_admin is not a known runtime role of the main database.");
  }

  @Test
  void localModeWarnsAboutTheAdministratorAndRefusesTheExtraMembership() throws SQLException {
    Logger logger = (Logger) LoggerFactory.getLogger(DatabaseRoleStartupCheck.class);
    ListAppender<ILoggingEvent> log = new ListAppender<>();
    log.start();
    try (ConfigurableApplicationContext context =
        start(
            "validator",
            List.of("validator", "test"),
            "okei_admin",
            "okei.environment=test",
            "logging.level.root=INFO")) {
      logger.addAppender(log);
      context.getBean(DatabaseRoleStartupCheck.class).afterSingletonsInstantiated();
      assertThat(log.list)
          .extracting(ILoggingEvent::getFormattedMessage)
          .containsExactly(
              "Local mode: the connection role of the main database is not a known runtime role;"
                  + " its memberships and attributes were not checked.");
    } finally {
      logger.detachAppender(log);
    }

    grant("app_queue", "app_validator");
    assertThat(
            refusalOf(() ->
                start(
                    "validator",
                    List.of("validator", "test"),
                    "app_validator",
                    "okei.environment=test",
                    "okei.database.migration-role=")))
        .startsWith("role app_validator is a member of app_queue.");
  }
}
