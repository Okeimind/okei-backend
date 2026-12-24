package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A cadeia inteira de {@code db/migration} aplicada por um administrador sem superusuário, dono do
 * banco, com {@code CREATEROLE}, {@code CREATEDB} e {@code BYPASSRLS}, como num PostgreSQL
 * gerenciado. As classes aninhadas rodam os testes de catálogo dos papéis, das funções, da RLS e do
 * esquema sobre um banco migrado assim, sem repetir asserção.
 *
 * <p>Os papéis são do cluster: cada caso começa sem nenhum e com bancos novos.
 */
@Testcontainers
class ManagedAdminMigrationIT {

  private static final String LOCATION = "classpath:db/migration";
  private static final String ONE = "managed_one";
  private static final String TWO = "managed_two";

  private static final List<String> LOGIN_ROLES =
      List.of("app_migrator", "app_api", "app_worker", "app_seal", "app_validator", "app_ops");

  private static final String LOGIN_ONLY =
      "login=true super=false createdb=false createrole=false replication=false bypassrls=false";

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static ManagedAdministrator administrator;

  @BeforeAll
  static void createAdministrator() throws SQLException {
    administrator = ManagedAdministrator.create(POSTGRES, ManagedAdministrator.MAIN_ATTRIBUTES);
  }

  @BeforeEach
  void freshDatabasesWithoutRoles() throws SQLException {
    administrator.cleanUp(List.of(ONE, TWO), "app_");
    administrator.superuser("postgres", "DROP ROLE IF EXISTS bait_group");
    administrator.createDatabase(ONE);
    administrator.createDatabase(TWO);
  }

  // A cadeia

  @Test
  void theWholeChainFinishesInTwoDatabasesOfTheSameCluster() throws SQLException {
    migrate(ONE);
    migrate(TWO);

    for (String database : List.of(ONE, TWO)) {
      assertThat(pendingMigrations(database)).as(database).isZero();
      assertThat(tableExists(database, "public.operator")).as(database).isTrue();
    }
    for (String role : LOGIN_ROLES) {
      assertThat(administrator.attributes(role)).as(role).isEqualTo(LOGIN_ONLY);
    }
    assertThat(administrator.attributes("app_queue"))
        .isEqualTo(LOGIN_ONLY.replace("login=true", "login=false"));
    assertThat(administrator.attributes("app_bootstrap"))
        .isEqualTo(
            LOGIN_ONLY
                .replace("login=true", "login=false")
                .replace("bypassrls=false", "bypassrls=true"));
  }

  /** Duas migrações livres, ao mesmo tempo, em dois bancos do mesmo cluster. */
  @Test
  void twoMigrationsAtTheSameTimeBothFinish() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<?>> migrations = new ArrayList<>();
      for (String database : List.of(ONE, TWO)) {
        migrations.add(pool.submit(() -> migrate(database)));
      }
      for (Future<?> migration : migrations) {
        migration.get(120, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(pendingMigrations(ONE)).isZero();
    assertThat(pendingMigrations(TWO)).isZero();
  }

  /**
   * Outra sessão cria o papel e só confirma quando a migração já espera por ela no {@code CREATE
   * ROLE}: a migração recebe {@code unique_violation}, e não {@code duplicate_object}, e segue.
   */
  @ParameterizedTest
  @CsvSource({"app_api, LOGIN", "app_bootstrap, BYPASSRLS", "app_queue, NOLOGIN"})
  void roleCreatedAtTheSameTimeInAnotherDatabaseDoesNotStopTheMigration(
      String role, String attributes) throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (Connection other = administrator.connect(TWO);
        Statement statement = other.createStatement()) {
      other.setAutoCommit(false);
      statement.execute("CREATE ROLE " + role + " " + attributes);
      Future<?> migration = pool.submit(() -> migrate(ONE));
      administrator.awaitLockWait(ONE, migration);
      assertThat(migration).isNotDone();
      other.commit();
      migration.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }

    migrate(TWO);
    assertThat(pendingMigrations(ONE)).isZero();
    assertThat(pendingMigrations(TWO)).isZero();
  }

  // Papéis criados por outro administrador

  /**
   * Os papéis já existem, criados por outro, com os atributos certos, e quem migra recebeu as
   * filiações do guia: a cadeia termina sem {@code ADMIN} sobre nenhum deles, o que prova que
   * nenhum {@code ALTER ROLE} e nenhum {@code GRANT} de papel foi emitido.
   */
  @Test
  void rolesCreatedByAnotherAdministratorPassWithoutAdminOverThem() throws SQLException {
    for (String role : LOGIN_ROLES) {
      administrator.superuser("postgres", "CREATE ROLE " + role + " LOGIN");
    }
    administrator.superuser(
        "postgres", "CREATE ROLE app_bootstrap BYPASSRLS", "CREATE ROLE app_queue");
    for (String owner : List.of("app_migrator", "app_bootstrap", "app_queue")) {
      administrator.superuser(
          "postgres",
          "GRANT " + owner + " TO " + administrator.name() + " WITH SET TRUE, INHERIT TRUE");
    }

    migrate(ONE);

    assertThat(pendingMigrations(ONE)).isZero();
    assertThat(
            administrator.query(
                "postgres",
                "SELECT r.rolname FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.roleid"
                    + " WHERE starts_with(r.rolname, 'app_') AND m.admin_option"))
        .isEmpty();
  }

  /** Sem a filiação no papel que outro criou, a recusa é a do PostgreSQL, que nomeia o papel. */
  @ParameterizedTest
  @CsvSource({"app_migrator, LOGIN", "app_bootstrap, BYPASSRLS", "app_queue, NOLOGIN"})
  void ownerRoleCreatedByAnotherAdministratorNeedsTheGrantFirst(String role, String attributes)
      throws SQLException {
    administrator.superuser("postgres", "CREATE ROLE " + role + " " + attributes);

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains("permission denied to grant role \"" + role + "\""));
  }

  /**
   * O atributo que amplia poder num papel que não deve tê-lo para a migração, com ou sem {@code
   * ADMIN} de quem migra sobre o papel, e não sai dele. O papel de login vem sem {@code LOGIN}: a
   * recusa vem antes da correção do que falta.
   */
  @ParameterizedTest
  @CsvSource({
    "app_api, SUPERUSER",
    "app_api, REPLICATION",
    "app_api, BYPASSRLS",
    "app_api, CREATEROLE",
    "app_api, CREATEDB",
    "app_bootstrap, SUPERUSER",
    "app_bootstrap, REPLICATION",
    "app_bootstrap, CREATEROLE",
    "app_bootstrap, CREATEDB",
    "app_bootstrap, LOGIN",
    "app_queue, SUPERUSER",
    "app_queue, REPLICATION",
    "app_queue, BYPASSRLS",
    "app_queue, CREATEROLE",
    "app_queue, CREATEDB",
    "app_queue, LOGIN"
  })
  void attributeThatWidensPowerMakesTheMigrationFailNamingItAndStays(String role, String attribute)
      throws SQLException {
    String password = MigratedPostgres.generatedPassword();
    administrator.superuser(
        "postgres", "CREATE ROLE " + role + " " + attribute + " PASSWORD '" + password + "'");

    for (String grant : List.of("SELECT 1", adminOver(role))) {
      administrator.superuser("postgres", grant);
      assertThatThrownBy(() -> migrate(ONE))
          .as(grant)
          .satisfies(failure ->
              assertThat(ManagedAdministrator.messages(failure))
                  .contains("role " + role + " has the " + attribute + " attribute; remove it")
                  .doesNotContain(password));
      assertThat(administrator.attributes(role))
          .contains(ManagedAdministrator.attributeName(attribute) + "=true");
    }
  }

  @Test
  void everyExtraAttributeOfARoleIsNamedAtOnce() throws SQLException {
    administrator.superuser("postgres", "CREATE ROLE app_queue LOGIN CREATEDB BYPASSRLS");

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains("role app_queue has the BYPASSRLS, CREATEDB, LOGIN attribute;"));
  }

  /** O atributo que só falta é dado, e o log do Flyway traz o aviso com o papel e o atributo. */
  @ParameterizedTest
  @CsvSource({
    "app_migrator, NOLOGIN, LOGIN",
    "app_api, NOLOGIN, LOGIN",
    "app_worker, NOLOGIN, LOGIN",
    "app_seal, NOLOGIN, LOGIN",
    "app_validator, NOLOGIN, LOGIN",
    "app_bootstrap, NOBYPASSRLS, BYPASSRLS"
  })
  void missingAttributeIsAddedWithAWarningNamingIt(String role, String without, String missing)
      throws SQLException {
    administrator.run(ONE, "CREATE ROLE " + role + " " + without);
    assertThat(administrator.attributes(role))
        .contains(ManagedAdministrator.attributeName(missing) + "=false");

    assertThat(administrator.migrationWarnings(ONE, LOCATION))
        .filteredOn(warning -> warning.contains(" lacks "))
        .singleElement()
        .asString()
        .contains("role " + role + " lacks the " + missing + " attribute; this migration adds it");

    assertThat(pendingMigrations(ONE)).isZero();
    assertThat(administrator.attributes(role))
        .contains(ManagedAdministrator.attributeName(missing) + "=true");
  }

  /** Num cluster novo e num segundo banco dele nada falta, e o log não traz aviso de atributo. */
  @Test
  void rolesTheChainCreatesNeedNoCorrection() {
    for (String database : List.of(ONE, TWO)) {
      assertThat(administrator.migrationWarnings(database, LOCATION))
          .as(database)
          .noneMatch(warning -> warning.contains(" lacks "));
    }
  }

  /** Sem {@code ADMIN} sobre o papel, a recusa de dar o que falta é a do PostgreSQL. */
  @Test
  void missingAttributeOfARoleOfAnotherAdministratorMakesTheMigrationFail() throws SQLException {
    administrator.superuser("postgres", "CREATE ROLE app_api NOLOGIN");

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains("permission denied to alter role")
                .contains("\"app_api\""));
    assertThat(administrator.attributes("app_api")).contains("login=false");
  }

  /**
   * O papel de runtime que assumiria o dono das tabelas: a migração falha nomeando os dois. Quem
   * migra tem a filiação do guia, então nada além da conferência pararia a cadeia.
   */
  @Test
  void runtimeRoleThatIsAMemberOfTheTableOwnerMakesTheMigrationFailNamingBoth()
      throws SQLException {
    administrator.superuser(
        "postgres",
        "CREATE ROLE app_migrator LOGIN",
        "CREATE ROLE app_api LOGIN",
        "GRANT app_migrator TO app_api",
        "GRANT app_migrator TO " + administrator.name() + " WITH SET TRUE, INHERIT TRUE");

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains("role app_api is a member of app_migrator"));
    assertThat(functionExists(ONE, "open_tenant_context")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "app_migrator",
        "app_api",
        "app_worker",
        "app_seal",
        "app_validator",
        "app_bootstrap",
        "app_queue"
      })
  void anExtraMembershipOfAnyRoleMakesTheMigrationFail(String role) throws SQLException {
    administrator.superuser(
        "postgres", "CREATE ROLE bait_group", "CREATE ROLE " + role, "GRANT bait_group TO " + role);

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains("role " + role + " is a member of bait_group"));
  }

  // Pré-condições do administrador

  /** O administrador sem {@code BYPASSRLS} não o dá ao app_bootstrap, e nada fica no banco. */
  @Test
  void administratorWithoutBypassRlsFailsAndLeavesNothingBehind() throws SQLException {
    administrator.superuser("postgres", "ALTER ROLE " + administrator.name() + " NOBYPASSRLS");
    try {
      assertThatThrownBy(() -> migrate(ONE))
          .satisfies(failure ->
              assertThat(ManagedAdministrator.messages(failure))
                  .contains("permission denied to create role")
                  .contains("BYPASSRLS"));
    } finally {
      administrator.superuser("postgres", "ALTER ROLE " + administrator.name() + " BYPASSRLS");
    }

    assertThat(functionExists(ONE, "open_tenant_context")).isFalse();
    assertThat(
            administrator.query(
                ONE,
                "SELECT count(*)::text FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace"
                    + " AND NOT starts_with(c.relname, 'flyway_schema_history')"))
        .containsExactly("0");
    assertThat(
            administrator.query(
                "postgres", "SELECT rolname FROM pg_roles WHERE starts_with(rolname, 'app_')"))
        .isEmpty();
  }

  /**
   * Com os atributos certos e o CREATE no schema, para o Flyway criar o histórico, mas sem a posse
   * do banco: a primeira instrução da V1 recusa e diz o motivo. O controle é a cadeia inteira, com
   * o mesmo administrador dono do banco.
   */
  @Test
  void administratorThatDoesNotOwnTheDatabaseIsRefusedWithAClearMessage() throws SQLException {
    administrator.superuser("postgres", "ALTER DATABASE " + ONE + " OWNER TO CURRENT_USER");
    administrator.superuser(ONE, "GRANT CREATE ON SCHEMA public TO " + administrator.name());

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains(
                    "role "
                        + administrator.name()
                        + " does not own database "
                        + ONE
                        + "; migrations must be applied by the database owner"));
    assertThat(
            administrator.query(
                "postgres", "SELECT rolname FROM pg_roles WHERE starts_with(rolname, 'app_')"))
        .isEmpty();
  }

  // Catálogo, sobre um banco migrado pelo mesmo tipo de administrador

  @Nested
  class FunctionCatalog extends BootstrapCatalogIT {
    @Override
    MigratedPostgres migrated(PostgreSQLContainer container) throws SQLException {
      return MigratedPostgres.migrateAsManagedAdministrator(container);
    }
  }

  @Nested
  class RoleAndRlsCatalog extends RlsCatalogIT {
    @Override
    MigratedPostgres migrated(PostgreSQLContainer container) throws SQLException {
      return MigratedPostgres.migrateAsManagedAdministrator(container);
    }
  }

  @Nested
  class SchemaCatalog extends SchemaConstraintsIT {
    @Override
    MigratedPostgres migrated(PostgreSQLContainer container) throws SQLException {
      return MigratedPostgres.migrateAsManagedAdministrator(container);
    }
  }

  // Apoio

  private static String adminOver(String role) {
    return "GRANT " + role + " TO " + administrator.name() + " WITH ADMIN TRUE, SET FALSE";
  }

  private static void migrate(String database) {
    administrator.flyway(database, LOCATION).load().migrate();
  }

  private static int pendingMigrations(String database) {
    return administrator.flyway(database, LOCATION).load().info().pending().length;
  }

  private static boolean tableExists(String database, String table) throws SQLException {
    return administrator
        .query(database, "SELECT (to_regclass('" + table + "') IS NOT NULL)::text")
        .contains("true");
  }

  private static boolean functionExists(String database, String function) throws SQLException {
    return !administrator
        .query(database, "SELECT proname FROM pg_proc WHERE proname = '" + function + "'")
        .isEmpty();
  }
}
