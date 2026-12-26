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
import io.github.okeimind.shared.pdf.gate.TestPdfGate;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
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
    if (!process.equals("worker")) {
      TestPdfGate.register(properties::put);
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

  /** Quem é membro do administrador chega aos papéis donos por ele. */
  @Test
  void runtimeRoleThatIsAMemberOfTheAdministratorStopsTheProcess() throws SQLException {
    grant("okei_admin", "app_api");

    assertThat(refusalOf(() -> start("api"))).startsWith("role app_api is a member of okei_admin.");
  }

  @Test
  void runtimeRoleThatReachesTheAdministratorByAnotherRoleStopsTheProcess() throws SQLException {
    main("CREATE ROLE administrators NOLOGIN", "DROP ROLE administrators");
    main("GRANT okei_admin TO administrators", "REVOKE okei_admin FROM administrators");
    assertStarts(() -> start("api"));

    grant("administrators", "app_api");
    assertThat(refusalOf(() -> start("api")))
        .startsWith("role app_api is a member of administrators.");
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

  // Atributos e filiações dos papéis donos

  @Test
  void loginGivenToAnOwnerRoleStopsEveryProcessOfTheDatabase() throws SQLException {
    main("ALTER ROLE app_queue LOGIN", "ALTER ROLE app_queue NOLOGIN");

    for (String process : MAIN_ROLES.keySet()) {
      assertThat(refusalOf(() -> start(process)))
          .as(process)
          .isEqualTo(
              "owner role app_queue has the attribute LOGIN."
                  + " Remove it with ALTER ROLE and start again.");
    }
  }

  /** Sem ele, a RLS forçada esconde os jobs de todos os tenants, e a fila parece vazia. */
  @Test
  void bootstrapOwnerWithoutTheAttributeThatIgnoresTheRlsStopsEveryProcess() throws SQLException {
    main("ALTER ROLE app_bootstrap NOBYPASSRLS", "ALTER ROLE app_bootstrap BYPASSRLS");

    for (String process : MAIN_ROLES.keySet()) {
      assertThat(refusalOf(() -> start(process)))
          .as(process)
          .startsWith("owner role app_bootstrap lacks the attribute BYPASSRLS.");
    }
  }

  @Test
  void ownerRoleOfTheTablesWithoutLoginDoesNotStopTheProcess() throws SQLException {
    main("ALTER ROLE app_migrator NOLOGIN", "ALTER ROLE app_migrator LOGIN");

    assertStarts(() -> start("api"));
  }

  @Test
  void superuserGivenToTheOwnerOfTheTablesStopsTheProcess() throws SQLException {
    main("ALTER ROLE app_migrator SUPERUSER", "ALTER ROLE app_migrator NOSUPERUSER");

    for (String process : List.of("api", "validator", "ops")) {
      assertThat(refusalOf(() -> start(process)))
          .as(process)
          .startsWith("owner role app_migrator has the attribute SUPERUSER.");
    }
  }

  @Test
  void membershipGrantedToAnOwnerRoleStopsTheProcess() throws SQLException {
    grant("pg_write_all_data", "app_queue");

    for (String process : List.of("api", "validator", "ops")) {
      assertThat(refusalOf(() -> start(process)))
          .as(process)
          .startsWith("owner role app_queue is a member of pg_write_all_data.");
    }
  }

  @Test
  void ownerRoleOfTheKeystoreIsCheckedToo() throws SQLException {
    keystore("ALTER ROLE ks_migrator CREATEDB", "ALTER ROLE ks_migrator NOCREATEDB");
    for (String process : List.of("api", "worker", "seal")) {
      assertThat(refusalOf(() -> start(process)))
          .as(process)
          .startsWith("owner role ks_migrator has the attribute CREATEDB.");
    }
    keystore("ALTER ROLE ks_migrator NOCREATEDB", "ALTER ROLE ks_migrator NOCREATEDB");
    grant("pg_monitor", "ks_migrator");
    assertThat(refusalOf(() -> start("seal")))
        .startsWith("owner role ks_migrator is a member of pg_monitor.");
  }

  // Sessão de um papel que age como outro

  /** A URL que entra com o usuário dela e já age como {@code role}. */
  private static String switchedTo(String role, String url) {
    return url + (url.contains("?") ? "&" : "?") + "options=-c%20role%3D" + role;
  }

  private static String[] connection(String prefix, String url, String user, String password) {
    return new String[] {
      prefix + "url=" + url, prefix + "username=" + user, prefix + "password=" + password
    };
  }

  /** O que a recusa evita: o papel de entrada volta com um comando. */
  @Test
  void sessionThatActsAsAnotherRoleTakesItsOwnRoleBack() throws SQLException {
    try (Connection connection =
            DriverManager.getConnection(
                switchedTo("app_api", POSTGRES.getJdbcUrl()),
                POSTGRES.getUsername(),
                POSTGRES.getPassword());
        Statement statement = connection.createStatement()) {
      assertThat(text(statement, "SELECT current_user || ' ' || session_user"))
          .isEqualTo("app_api okei_admin");
      statement.execute("SET ROLE NONE");
      assertThat(text(statement, "SELECT current_user || ' ' || session_user"))
          .isEqualTo("okei_admin okei_admin");
    }
  }

  private static String text(Statement statement, String sql) throws SQLException {
    try (ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getString(1);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal", "validator", "ops"})
  void administratorSwitchedToTheRuntimeRoleByTheAddressIsRefused(String process)
      throws SQLException {
    String role = MAIN_ROLES.get(process);
    String[] administrator =
        connection(
            "spring.datasource.",
            switchedTo(role, POSTGRES.getJdbcUrl()),
            POSTGRES.getUsername(),
            POSTGRES.getPassword());

    assertThat(refusalOf(() -> start(process, administrator)))
        .startsWith(
            "the connection to the main database acts as "
                + role
                + " but its session belongs to okei_admin.")
        .doesNotContain(POSTGRES.getPassword(), "options");
  }

  @ParameterizedTest
  @CsvSource({
    "api, okei.keystore.datasource., ks_app",
    "worker, okei.keystore.datasource., ks_app",
    "seal, okei.keystore.datasource., ks_app",
    "worker, okei.keystore.maintenance., ks_maintainer"
  })
  void administratorSwitchedToARoleOfTheKeystoreIsRefused(
      String process, String prefix, String role) throws SQLException {
    String[] administrator =
        connection(
            prefix,
            switchedTo(role, keystore.jdbcUrl()),
            KEYSTORE.getUsername(),
            KEYSTORE.getPassword());

    assertThat(refusalOf(() -> start(process, administrator)))
        .startsWith(
            "the connection to the keystore acts as "
                + role
                + " but its session belongs to okei_keystore_admin.")
        .doesNotContain(KEYSTORE.getPassword(), "options");
  }

  /** A troca gravada no papel de entrada não aparece em nenhuma configuração do processo. */
  @Test
  void roleChangedByTheConfigurationOfTheLoginRoleIsRefused() throws SQLException {
    main("CREATE ROLE switcher LOGIN SUPERUSER", "DROP ROLE switcher");
    inMain("ALTER ROLE switcher SET role = 'app_validator'");

    assertThat(refusalOf(() -> start("validator", List.of("validator"), "switcher")))
        .startsWith(
            "the connection to the main database acts as app_validator but its session belongs to"
                + " switcher.");
  }

  @Test
  void roleChangedByTheConfigurationOfTheDatabaseIsRefused() throws SQLException {
    main(
        "ALTER DATABASE okei SET role = 'app_validator'",
        "SET ROLE NONE; ALTER DATABASE okei RESET role");

    assertThat(refusalOf(() -> start("validator", List.of("validator"), "okei_admin")))
        .startsWith(
            "the connection to the main database acts as app_validator but its session belongs to"
                + " okei_admin.");
  }

  /**
   * O comando inicial do pool também troca o papel, e o modo local não o aceita. A troca da sessão
   * inteira deixa o {@code session_user} igual ao papel.
   */
  @ParameterizedTest
  @ValueSource(strings = {"SET ROLE app_validator", "SET SESSION AUTHORIZATION app_validator"})
  void roleChangedByTheInitialCommandOfThePoolIsRefusedInTheLocalModeToo(String sql)
      throws SQLException {
    String command = "spring.datasource.hikari.connection-init-sql=" + sql;
    String reason =
        "the connection to the main database acts as app_validator but its session belongs to"
            + " okei_admin.";

    assertThat(refusalOf(() -> start("validator", List.of("validator"), "okei_admin", command)))
        .startsWith(reason);
    assertThat(
            refusalOf(() ->
                start(
                    "validator",
                    List.of("validator", "test"),
                    "okei_admin",
                    command,
                    "okei.environment=test")))
        .startsWith(reason);
  }

  /** O pool conecta pelo {@code DataSource} do driver, com outra URL, e a conferência recusa. */
  @Test
  void poolWithItsOwnDataSourceClassIsRefused() {
    assertThatThrownBy(() ->
            start(
                    "api",
                    "spring.datasource.hikari.data-source-class-name="
                        + "org.postgresql.ds.PGSimpleDataSource",
                    "spring.datasource.hikari.data-source-properties.url="
                        + switchedTo("app_worker", POSTGRES.getJdbcUrl()))
                .close())
        .hasStackTraceContaining(
            "Refusing to start: spring.datasource.hikari.data-source-class-name and");
  }

  // Pool do limitador

  @Test
  void limiterWithAnotherUserThanTheCheckedOneStopsTheApi() throws SQLException {
    assertThat(
            refusalOf(() ->
                start(
                    "api",
                    "spring.datasource.hikari.username=app_worker",
                    "spring.datasource.hikari.password=" + database.passwordOf("app_worker"))))
        .startsWith(
            "the rate limiter connects to the main database as app_api and the connection pool as"
                + " app_worker.");
  }

  // Consulta e comando do guia

  /** Os blocos de SQL da seção do guia: a consulta e o comando. */
  private static List<String> guideCommands() throws IOException {
    String guide =
        Files.readString(
            Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
                .toAbsolutePath()
                .getParent()
                .resolve("docs/dev/implantacao-das-migracoes.md"));
    String section = guide.substring(guide.indexOf("\n### Quem concedeu uma filiação\n"));
    List<String> blocks =
        Pattern.compile("(?s)```sql\n(.*?)```")
            .matcher(section.substring(0, section.indexOf("\n## ")))
            .results()
            .map(block -> block.group(1))
            .toList();
    assertThat(blocks).hasSize(2);
    return blocks;
  }

  /** Papel, membro e quem concedeu, pela consulta do guia. */
  private static List<String> grants(Connection connection, String administrator)
      throws IOException, SQLException {
    List<String> grants = new ArrayList<>();
    String query = guideCommands().getFirst().replace("administrador_que_migra", administrator);
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(query)) {
      while (result.next()) {
        grants.add(result.getString(1) + " " + result.getString(2) + " " + result.getString(3));
      }
    }
    return grants;
  }

  @Test
  void queryOfTheGuideOnlyShowsTheAdministratorAndTheCheckpointRole() throws Exception {
    try (Connection runtime = database.connectAs("app_validator");
        Connection keys = keystore.app()) {
      assertThat(grants(runtime, "okei_admin"))
          .containsExactly(
              "app_bootstrap okei_admin okei_admin",
              "app_migrator okei_admin okei_admin",
              "app_queue okei_admin okei_admin");
      assertThat(grants(keys, "okei_keystore_admin"))
          .containsExactly(
              "ks_migrator okei_keystore_admin okei_keystore_admin",
              "pg_checkpoint ks_maintainer okei_keystore_admin");
    }
  }

  @Test
  void queryOfTheGuideShowsTheMembersOfTheAdministrator() throws Exception {
    main("CREATE ROLE administrators NOLOGIN", "DROP ROLE administrators");
    main("GRANT okei_admin TO administrators", "REVOKE okei_admin FROM administrators");

    try (Connection runtime = database.connectAs("app_validator")) {
      assertThat(grants(runtime, "okei_admin")).contains("okei_admin administrators okei_admin");
    }
  }

  /** O {@code REVOKE} simples do superusuário não alcança a concessão que outro papel fez. */
  @Test
  void onlyTheCommandOfTheGuideRemovesTheGrantOfAnotherRole() throws Exception {
    main("CREATE ROLE intruder", "DROP ROLE intruder");
    main(
        "CREATE ROLE second_admin",
        "REVOKE pg_monitor FROM second_admin CASCADE; DROP ROLE second_admin");
    inMain("GRANT pg_monitor TO second_admin WITH ADMIN TRUE");
    inMain("SET ROLE second_admin; GRANT pg_monitor TO app_api WITH ADMIN TRUE");
    inMain("SET ROLE app_api; GRANT pg_monitor TO intruder");

    inMain("REVOKE pg_monitor FROM app_api");
    assertThat(refusalOf(() -> start("api"))).startsWith("role app_api is a member of pg_monitor.");
    try (Connection runtime = database.connectAs("app_validator")) {
      assertThat(grants(runtime, "okei_admin")).contains("pg_monitor app_api second_admin");
    }

    String revoke =
        guideCommands()
            .get(1)
            .replace("papel_concedido", "pg_monitor")
            .replace("papel_membro", "app_api")
            .replace("quem_concedeu", "second_admin");
    // Sem CASCADE, a concessão que o app_api fez ao outro papel segura o comando.
    assertThatThrownBy(() -> inMain(revoke.replace(" CASCADE", "")))
        .hasRootCauseInstanceOf(SQLException.class)
        .hasStackTraceContaining("dependent privileges exist");
    // Um papel qualquer não roda o comando.
    assertThatThrownBy(() -> inMain("SET ROLE intruder; " + revoke))
        .hasStackTraceContaining("permission denied to revoke");

    inMain(revoke);
    try (Connection runtime = database.connectAs("app_validator")) {
      assertThat(grants(runtime, "okei_admin")).noneMatch(grant -> grant.startsWith("pg_monitor"));
    }
    assertStarts(() -> start("api"));
  }

  /** A filiação de quem cria um papel sem ser superusuário não sai pelas mãos do criador. */
  @Test
  void creatorOfARoleCannotRemoveItsOwnMembership() throws SQLException {
    main("CREATE ROLE creator CREATEROLE", "DROP ROLE creator");
    main("SET ROLE creator; CREATE ROLE created", "DROP ROLE created");
    inMain("SET ROLE creator; GRANT created TO creator WITH SET TRUE, INHERIT TRUE");

    inMain("SET ROLE creator; REVOKE created FROM creator GRANTED BY creator CASCADE");
    assertThatThrownBy(() ->
            inMain("SET ROLE creator; REVOKE created FROM creator GRANTED BY okei_admin CASCADE"))
        .hasStackTraceContaining("permission denied to revoke privileges granted by role");

    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      assertThat(
              text(
                  statement,
                  "SELECT string_agg(grantor::regrole || ' ' || admin_option || ' ' ||"
                      + " inherit_option || ' ' || set_option, ', ')"
                      + " FROM pg_auth_members WHERE member = 'creator'::regrole"))
          .isEqualTo("okei_admin true false false");
    }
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
