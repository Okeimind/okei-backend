package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A migração do papel da ferramenta com um administrador do banco sem superusuário, como num
 * PostgreSQL gerenciado: o administrador é dono do banco, tem {@code CREATEROLE} e {@code
 * BYPASSRLS} e pode assumir os papéis donos. As migrações anteriores rodam com o superusuário do
 * contêiner. Os casos: o papel não existe; já existe, criado por outro, com os atributos certos;
 * tem um atributo ou uma filiação a mais; está sem o {@code LOGIN}; e é criado ao mesmo tempo por
 * outra sessão, o que chega como {@code unique_violation}.
 */
@Testcontainers
class OpsRoleMigrationIT {

  private static final String ADMIN = "okei_managed_admin";
  private static final String LAST_BEFORE = "21";

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final List<String> DATABASES = new ArrayList<>();
  private static String adminPassword;
  private static int counter;

  @BeforeAll
  static void administrator() throws SQLException {
    byte[] bytes = new byte[24];
    new SecureRandom().nextBytes(bytes);
    adminPassword = HexFormat.of().formatHex(bytes);
    superuser(
        "postgres",
        "CREATE ROLE "
            + ADMIN
            + " LOGIN NOSUPERUSER CREATEROLE BYPASSRLS PASSWORD '"
            + adminPassword
            + "'");
  }

  /** Cada caso começa sem o papel no cluster, que é compartilhado pelos bancos do contêiner. */
  @BeforeEach
  void withoutTheOpsRole() throws SQLException {
    for (String database : DATABASES) {
      superuser(
          database,
          "DO $$ BEGIN IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'app_ops')"
              + " THEN EXECUTE 'DROP OWNED BY app_ops'; END IF; END $$");
    }
    superuser("postgres", "DROP ROLE IF EXISTS app_ops");
  }

  @Test
  void administratorWithoutSuperuserCreatesTheMissingRoleWithItsAttributes() throws SQLException {
    String database = databaseAtTheVersionBefore();

    assertThat(ManagedAdministrator.warningsOf(() -> migrateAsAdministrator(database)))
        .noneMatch(warning -> warning.contains(" lacks "));

    assertThat(attributes())
        .isEqualTo(
            "login=true super=false createdb=false createrole=false"
                + " replication=false bypassrls=false");
    assertThat(
            superuserQuery(
                database,
                "SELECT has_function_privilege('app_ops',"
                    + " 'public.open_tenant_context(text, text, uuid, uuid)', 'EXECUTE')::text"))
        .isEqualTo("true");
  }

  /**
   * O papel criado por um superusuário (como o script do Compose) com os atributos e os prazos
   * certos passa sem que o administrador tenha {@code ADMIN} sobre ele: nenhuma migração emite
   * {@code ALTER ROLE} quando nada difere.
   */
  @Test
  void roleCreatedByASuperuserWithTheRightAttributesPassesWithoutAdminOverIt() throws SQLException {
    String database = databaseAtTheVersionBefore();
    superuser(
        "postgres",
        "CREATE ROLE app_ops LOGIN",
        "ALTER ROLE app_ops SET statement_timeout = '60s'",
        "ALTER ROLE app_ops SET idle_in_transaction_session_timeout = '30s'");
    assertThat(
            superuserQuery(
                "postgres",
                "SELECT count(*)::text FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.roleid"
                    + " JOIN pg_roles a ON a.oid = m.member WHERE r.rolname = 'app_ops'"
                    + " AND a.rolname = '"
                    + ADMIN
                    + "'"))
        .isEqualTo("0");

    migrateAsAdministrator(database);

    assertThat(attributes()).startsWith("login=true super=false");
  }

  /** Sem os prazos e sem {@code ADMIN}, a cadeia para nomeando o papel, até a concessão. */
  @Test
  void roleOfAnotherAdministratorWithoutTheTimeoutsIsRefusedUntilTheGrant() throws SQLException {
    String database = databaseAtTheVersionBefore();
    superuser("postgres", "CREATE ROLE app_ops LOGIN");

    Throwable refusal = catchThrowable(() -> migrateAsAdministrator(database));
    assertThat(messages(refusal)).contains(ADMIN + " has no ADMIN OPTION on app_ops;");

    superuser("postgres", ManagedAdministrator.grantOfTheHint(refusal));
    migrateAsAdministrator(database);
    assertThat(
            superuserQuery(
                "postgres",
                "SELECT array_to_string(s.setconfig, ',') FROM pg_db_role_setting s"
                    + " JOIN pg_roles r ON r.oid = s.setrole WHERE r.rolname = 'app_ops'"))
        .contains("statement_timeout=60s", "idle_in_transaction_session_timeout=30s");
  }

  /**
   * O atributo a mais faz a migração falhar nomeando o papel e o atributo, sem tirá-lo, tenha o
   * administrador {@code ADMIN} sobre o papel ou não. Com {@code ADMIN}, ele poderia tirar o {@code
   * BYPASSRLS} e o {@code CREATEROLE}.
   */
  @ParameterizedTest
  @ValueSource(strings = {"SUPERUSER", "REPLICATION", "BYPASSRLS", "CREATEROLE", "CREATEDB"})
  void extraAttributeMakesTheMigrationFailNamingItAndStays(String attribute) throws SQLException {
    String database = databaseAtTheVersionBefore();
    superuser("postgres", "CREATE ROLE app_ops LOGIN " + attribute);

    for (String step : List.of("SELECT 1", "GRANT app_ops TO " + ADMIN + " WITH ADMIN TRUE")) {
      superuser("postgres", step);
      assertThatThrownBy(() -> migrateAsAdministrator(database))
          .as(step)
          .satisfies(failure ->
              assertThat(messages(failure))
                  .contains("role app_ops has the " + attribute + " attribute; remove it"));
      assertThat(attributes()).contains(ManagedAdministrator.attributeName(attribute) + "=true");
      assertThat(superuserQuery(database, "SELECT (to_regclass('public.operator') IS NULL)::text"))
          .isEqualTo("true");
    }
  }

  /**
   * O papel pré-criado como membro de outro papel passaria pela conferência de atributos e poderia
   * assumir o papel a mais (aqui o dono das tabelas): a migração falha nomeando o papel e a
   * filiação, e não cria nada.
   */
  @Test
  void roleThatIsAMemberOfAnotherRoleMakesTheMigrationFailNamingTheMembership()
      throws SQLException {
    String database = databaseAtTheVersionBefore();
    superuser("postgres", "CREATE ROLE app_ops LOGIN", "GRANT app_migrator TO app_ops");

    assertThatThrownBy(() -> migrateAsAdministrator(database))
        .satisfies(failure ->
            assertThat(messages(failure)).contains("role app_ops is a member of app_migrator"));
    assertThat(superuserQuery(database, "SELECT (to_regclass('public.operator') IS NULL)::text"))
        .isEqualTo("true");
  }

  /** O {@code LOGIN} que só falta é dado, e o log do Flyway traz o aviso. */
  @Test
  void missingLoginIsAddedWithAWarningNamingTheRole() throws SQLException {
    String database = databaseAtTheVersionBefore();
    try (Connection connection = connect("postgres", ADMIN, adminPassword);
        Statement statement = connection.createStatement()) {
      statement.execute("CREATE ROLE app_ops NOLOGIN");
    }

    assertThat(ManagedAdministrator.warningsOf(() -> migrateAsAdministrator(database)))
        .filteredOn(warning -> warning.contains(" lacks "))
        .singleElement()
        .asString()
        .contains("role app_ops lacks the LOGIN attribute; this migration adds it");
    assertThat(attributes())
        .isEqualTo(
            "login=true super=false createdb=false createrole=false"
                + " replication=false bypassrls=false");
  }

  /** Sem {@code ADMIN} sobre o papel, a recusa de dar o que falta é a do PostgreSQL. */
  @Test
  void missingLoginOfARoleOfAnotherAdministratorMakesTheMigrationFail() throws SQLException {
    String database = databaseAtTheVersionBefore();
    superuser("postgres", "CREATE ROLE app_ops NOLOGIN");

    assertThatThrownBy(() -> migrateAsAdministrator(database))
        .satisfies(failure ->
            assertThat(messages(failure))
                .contains("permission denied to alter role")
                .contains("\"app_ops\""));
    assertThat(attributes()).startsWith("login=false");
    assertThat(superuserQuery(database, "SELECT (to_regclass('public.operator') IS NULL)::text"))
        .isEqualTo("true");
  }

  /**
   * Sem poder passar a função ao {@code app_queue}, a migração que a cria falha com mensagem
   * própria e não deixa a função para trás. Com a concessão do guia, a cadeia continua dela.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "REVOKE app_queue FROM " + ADMIN,
        "GRANT app_queue TO " + ADMIN + " WITH SET FALSE, INHERIT TRUE"
      })
  void administratorWhoCannotAssumeTheQueueOwnerIsToldWhatToGrant(String without)
      throws SQLException {
    String database = databaseAtTheVersionBefore();
    superuser("postgres", without);
    String function = "SELECT (to_regprocedure('public.release_job(uuid, uuid)') IS NULL)::text";

    assertThatThrownBy(() -> migrateAsAdministrator(database))
        .satisfies(failure ->
            assertThat(messages(failure))
                .contains("role " + ADMIN + " lacks the SET option on role app_queue; grant it")
                .contains(
                    "a superuser or a role with ADMIN on app_queue runs: GRANT app_queue TO "
                        + ADMIN
                        + " WITH SET TRUE, INHERIT TRUE;"
                        + " see docs/dev/implantacao-das-migracoes.md"));
    assertThat(superuserQuery(database, function)).isEqualTo("true");

    superuser("postgres", "GRANT app_queue TO " + ADMIN + " WITH SET TRUE, INHERIT TRUE");
    migrateAsAdministrator(database);
    assertThat(superuserQuery(database, function)).isEqualTo("false");
  }

  /**
   * Outra sessão cria o papel e só confirma depois que a migração chegou ao {@code CREATE ROLE}: a
   * migração espera a linha do catálogo e recebe {@code unique_violation}, e não {@code
   * duplicate_object}. Ela segue e termina.
   */
  @Test
  void roleCreatedAtTheSameTimeByAnotherSessionDoesNotStopTheMigration() throws Exception {
    String database = databaseAtTheVersionBefore();
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (Connection other = connect("postgres", POSTGRES.getUsername(), POSTGRES.getPassword())) {
      other.setAutoCommit(false);
      try (Statement statement = other.createStatement()) {
        statement.execute("CREATE ROLE app_ops LOGIN");
        // Com os prazos já certos, a corrida é só a da criação do papel.
        statement.execute("ALTER ROLE app_ops SET statement_timeout = '60s'");
        statement.execute("ALTER ROLE app_ops SET idle_in_transaction_session_timeout = '30s'");
      }
      Future<?> migration =
          pool.submit(() -> {
            migrateAsAdministrator(database);
            return null;
          });
      Thread.sleep(800);
      assertThat(migration).isNotDone();
      other.commit();
      migration.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertThat(attributes()).startsWith("login=true super=false");
  }

  /** Duas migrações em dois bancos do mesmo cluster, liberadas juntas, terminam as duas. */
  @Test
  void twoMigrationsInTwoDatabasesOfTheSameClusterBothFinish() throws Exception {
    String one = databaseAtTheVersionBefore();
    String two = databaseAtTheVersionBefore();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<?>> migrations = new ArrayList<>();
      for (String database : List.of(one, two)) {
        migrations.add(
            pool.submit(() -> {
              migrateAsAdministrator(database);
              return null;
            }));
      }
      for (Future<?> migration : migrations) {
        migration.get(120, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    for (String database : List.of(one, two)) {
      assertThat(
              superuserQuery(database, "SELECT (to_regclass('public.operator') IS NOT NULL)::text"))
          .isEqualTo("true");
    }
  }

  // Apoio

  /**
   * Banco novo, com o administrador como dono, e as migrações até a versão anterior à da ferramenta
   * aplicadas pelo superusuário, que por isso criou os outros papéis. Em seguida, as concessões do
   * guia de implantação, a de assumir os papéis donos e a de administrar os de runtime que já
   * existem, e a de gravar o histórico do Flyway.
   */
  private static String databaseAtTheVersionBefore() throws SQLException {
    String database = "ops_role_" + (++counter);
    superuser("postgres", "CREATE DATABASE " + database + " OWNER " + ADMIN);
    Flyway.configure()
        .dataSource(url(database), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .target(LAST_BEFORE)
        .load()
        .migrate();
    superuser(
        database,
        "GRANT app_migrator, app_bootstrap, app_queue TO " + ADMIN + " WITH SET TRUE, INHERIT TRUE",
        "GRANT app_api, app_worker, app_seal, app_validator TO "
            + ADMIN
            + " WITH ADMIN TRUE, SET FALSE, INHERIT FALSE",
        "GRANT ALL ON public.flyway_schema_history TO " + ADMIN);
    DATABASES.add(database);
    return database;
  }

  private static void migrateAsAdministrator(String database) {
    Flyway.configure()
        .dataSource(url(database), ADMIN, adminPassword)
        .locations("classpath:db/migration")
        .load()
        .migrate();
  }

  private static String attributes() throws SQLException {
    return superuserQuery(
        "postgres",
        "SELECT 'login=' || rolcanlogin || ' super=' || rolsuper || ' createdb=' || rolcreatedb"
            + " || ' createrole=' || rolcreaterole || ' replication=' || rolreplication"
            + " || ' bypassrls=' || rolbypassrls FROM pg_roles WHERE rolname = 'app_ops'");
  }

  private static String messages(Throwable failure) {
    StringBuilder text = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      text.append(cause.getMessage()).append('\n');
    }
    return text.toString();
  }

  private static String url(String database) {
    return MigratedPostgres.jdbcUrlOf(POSTGRES, database);
  }

  private static Connection connect(String database, String user, String password)
      throws SQLException {
    return DriverManager.getConnection(url(database), user, password);
  }

  private static void superuser(String database, String... statements) throws SQLException {
    try (Connection connection = connect(database, POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement statement = connection.createStatement()) {
      for (String sql : statements) {
        statement.execute(sql);
      }
    }
  }

  private static String superuserQuery(String database, String sql) throws SQLException {
    try (Connection connection = connect(database, POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getString(1);
    }
  }
}
