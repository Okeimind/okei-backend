package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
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
 * A cadeia inteira de {@code db/keystore} aplicada por um administrador sem superusuário, dono do
 * banco, só com {@code CREATEROLE}. Além disso ele precisa poder repassar os três direitos de WAL
 * do {@code ks_maintainer}; sem um deles, a cadeia falha e nomeia o que falta. A classe aninhada
 * roda os testes de catálogo do keystore sobre um banco migrado assim.
 */
@Testcontainers
class ManagedAdminKeystoreMigrationIT {

  private static final String LOCATION = "classpath:db/keystore";

  /** Uma versão anterior à que grava os prazos dos papéis de runtime. */
  private static final String BEFORE_THE_TIMEOUTS = "10";

  private static final String ONE = "keystore_one";
  private static final String TWO = "keystore_two";
  private static final List<String> ROLES = List.of("ks_migrator", "ks_app", "ks_maintainer");

  private static final String LOGIN_ONLY =
      "login=true super=false createdb=false createrole=false replication=false bypassrls=false";

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  private static ManagedAdministrator administrator;

  @BeforeAll
  static void createAdministrator() throws SQLException {
    administrator = ManagedAdministrator.create(KEYSTORE, ManagedAdministrator.KEYSTORE_ATTRIBUTES);
  }

  /** Bancos novos com os três direitos de WAL; o caso que não os quer os tira. */
  @BeforeEach
  void freshDatabasesWithoutRoles() throws SQLException {
    administrator.cleanUp(List.of(ONE, TWO), "ks_");
    administrator.superuser(
        "postgres",
        "DROP ROLE IF EXISTS bait_group",
        "REVOKE pg_monitor FROM " + administrator.name());
    for (String database : List.of(ONE, TWO)) {
      administrator.createDatabase(database);
      administrator.receiveWalRights(database);
    }
  }

  // A cadeia

  @Test
  void theWholeChainFinishesInTwoDatabasesOfTheSameCluster() throws SQLException {
    migrate(ONE);
    migrate(TWO);

    assertThat(pendingMigrations(ONE)).isZero();
    assertThat(pendingMigrations(TWO)).isZero();
    for (String role : ROLES) {
      assertThat(administrator.attributes(role)).as(role).isEqualTo(LOGIN_ONLY);
    }
  }

  /**
   * Outra sessão cria o papel e só confirma quando a migração já espera por ela no {@code CREATE
   * ROLE}: a migração recebe {@code unique_violation} e segue.
   */
  @ParameterizedTest
  @ValueSource(strings = {"ks_app", "ks_maintainer"})
  void roleCreatedAtTheSameTimeInAnotherDatabaseDoesNotStopTheMigration(String role)
      throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (Connection other = administrator.connect(TWO);
        Statement statement = other.createStatement()) {
      other.setAutoCommit(false);
      statement.execute("CREATE ROLE " + role + " LOGIN");
      Future<?> migration = pool.submit(() -> migrate(ONE));
      administrator.awaitLockWait(ONE, migration);
      assertThat(migration).isNotDone();
      other.commit();
      migration.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }

    assertThat(pendingMigrations(ONE)).isZero();
  }

  // Papéis que já existem

  /**
   * O atributo que amplia poder para a migração, com ou sem {@code ADMIN} de quem migra sobre o
   * papel, e não sai dele.
   */
  @ParameterizedTest
  @CsvSource({
    "ks_migrator, SUPERUSER",
    "ks_migrator, REPLICATION",
    "ks_migrator, BYPASSRLS",
    "ks_migrator, CREATEROLE",
    "ks_migrator, CREATEDB",
    "ks_maintainer, SUPERUSER",
    "ks_maintainer, REPLICATION",
    "ks_maintainer, BYPASSRLS",
    "ks_maintainer, CREATEROLE",
    "ks_maintainer, CREATEDB"
  })
  void attributeThatWidensPowerMakesTheMigrationFailNamingItAndStays(String role, String attribute)
      throws SQLException {
    String password = KeystorePostgres.generatedPassword();
    administrator.superuser(
        "postgres", "CREATE ROLE " + role + " " + attribute + " PASSWORD '" + password + "'");

    for (String grant :
        List.of(
            "SELECT 1",
            "GRANT " + role + " TO " + administrator.name() + " WITH ADMIN TRUE, SET FALSE")) {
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

  /** O {@code LOGIN} que só falta é dado, e o log do Flyway traz o aviso com o papel. */
  @ParameterizedTest
  @ValueSource(strings = {"ks_migrator", "ks_app", "ks_maintainer"})
  void missingLoginIsAddedWithAWarningNamingTheRole(String role) throws SQLException {
    administrator.run(ONE, "CREATE ROLE " + role + " NOLOGIN");

    assertThat(administrator.migrationWarnings(ONE, LOCATION))
        .filteredOn(warning -> warning.contains(" lacks "))
        .singleElement()
        .asString()
        .contains("role " + role + " lacks the LOGIN attribute; this migration adds it");

    assertThat(administrator.attributes(role)).isEqualTo(LOGIN_ONLY);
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

  @ParameterizedTest
  @ValueSource(strings = {"ks_migrator", "ks_app", "ks_maintainer"})
  void anExtraMembershipOfAnyRoleMakesTheMigrationFail(String role) throws SQLException {
    administrator.superuser(
        "postgres",
        "CREATE ROLE bait_group",
        "CREATE ROLE " + role + " LOGIN",
        "GRANT bait_group TO " + role);

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains("role " + role + " is a member of bait_group"));
  }

  /** A filiação esperada passa: num segundo banco do cluster, o papel já a tem. */
  @Test
  void maintainerThatIsAlreadyAMemberOfCheckpointPasses() throws SQLException {
    administrator.superuser(
        "postgres",
        "CREATE ROLE ks_maintainer LOGIN",
        "GRANT pg_checkpoint TO ks_maintainer",
        "GRANT ks_maintainer TO "
            + administrator.name()
            + " WITH ADMIN TRUE, SET FALSE, INHERIT FALSE");

    migrate(ONE);

    assertThat(pendingMigrations(ONE)).isZero();
  }

  @Test
  void maintainerWithCheckpointAndAnotherMembershipFailsNamingOnlyTheExtraOne()
      throws SQLException {
    administrator.superuser(
        "postgres",
        "CREATE ROLE ks_maintainer LOGIN",
        "GRANT pg_checkpoint TO ks_maintainer",
        "GRANT pg_monitor TO ks_maintainer");

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains("role ks_maintainer is a member of pg_monitor;"));
  }

  /**
   * Os três papéis criados por um superusuário, com as concessões do guia: a filiação ao {@code
   * ks_migrator} e o {@code ADMIN} sobre os outros dois, em que as migrações gravam ajuste de
   * sessão.
   */
  @Test
  void rolesCreatedByASuperuserPassWithTheGrantsOfTheGuide() throws SQLException {
    for (String role : ROLES) {
      administrator.superuser("postgres", "CREATE ROLE " + role + " LOGIN");
    }
    administrator.superuser(
        "postgres",
        "GRANT ks_migrator TO " + administrator.name() + " WITH SET TRUE, INHERIT TRUE",
        "GRANT ks_app, ks_maintainer TO "
            + administrator.name()
            + " WITH ADMIN TRUE, SET FALSE, INHERIT FALSE");

    migrate(ONE);

    assertThat(pendingMigrations(ONE)).isZero();
    for (String role : ROLES) {
      assertThat(administrator.attributes(role)).as(role).isEqualTo(LOGIN_ONLY);
    }
  }

  /** Sem a concessão, a recusa nomeia o papel; depois dela, a mesma migração passa. */
  @Test
  void maintainerOfAnotherAdministratorIsRefusedUntilTheGrant() throws SQLException {
    administrator.superuser("postgres", "CREATE ROLE ks_maintainer LOGIN");

    Throwable refusal = catchThrowable(() -> migrate(ONE));
    assertThat(ManagedAdministrator.messages(refusal))
        .contains(administrator.name() + " has no ADMIN OPTION on ks_maintainer;");
    String command = ManagedAdministrator.grantOfTheHint(refusal);
    assertThat(command).isEqualTo(adminOver("ks_maintainer"));

    administrator.superuser("postgres", command);
    migrate(ONE);
    assertThat(pendingMigrations(ONE)).isZero();
  }

  /**
   * O {@code ks_app} de outro administrador para já na migração antiga que grava os primeiros
   * ajustes dele, com a mensagem do PostgreSQL. O comando do guia destrava a cadeia inteira.
   */
  @Test
  void applicationRoleOfAnotherAdministratorStopsAtItsFirstSettingsUntilTheGrant()
      throws SQLException {
    administrator.superuser("postgres", "CREATE ROLE ks_app LOGIN");
    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains("permission denied to alter role"));
    assertThat(appliedVersions(ONE)).endsWith("4");

    administrator.superuser("postgres", adminOver("ks_app"));
    migrate(ONE);
    assertThat(pendingMigrations(ONE)).isZero();
  }

  /** Quem perde a concessão depois dos primeiros ajustes recebe a recusa com o nome e o comando. */
  @Test
  void applicationRoleWhoseGrantWasRevokedIsRefusedNamingIt() throws SQLException {
    administrator.superuser("postgres", "CREATE ROLE ks_app LOGIN", adminOver("ks_app"));
    administrator.flyway(ONE, LOCATION).target(BEFORE_THE_TIMEOUTS).load().migrate();
    administrator.superuser("postgres", "REVOKE ks_app FROM " + administrator.name());
    Throwable refusal = catchThrowable(() -> migrate(ONE));
    assertThat(ManagedAdministrator.messages(refusal))
        .contains(administrator.name() + " has no ADMIN OPTION on ks_app;");

    administrator.superuser("postgres", ManagedAdministrator.grantOfTheHint(refusal));
    migrate(ONE);
    assertThat(pendingMigrations(ONE)).isZero();
  }

  private static String adminOver(String role) {
    return "GRANT "
        + role
        + " TO "
        + administrator.name()
        + " WITH ADMIN TRUE, SET FALSE, INHERIT FALSE";
  }

  @Test
  void ownerRoleCreatedByASuperuserNeedsTheGrantFirst() throws SQLException {
    administrator.superuser("postgres", "CREATE ROLE ks_migrator LOGIN");

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains("permission denied to grant role \"ks_migrator\""));

    administrator.superuser(
        "postgres",
        "GRANT ks_migrator TO " + administrator.name() + " WITH SET TRUE, INHERIT TRUE");
    migrate(ONE);
    assertThat(pendingMigrations(ONE)).isZero();
  }

  // Pré-condições do administrador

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
    assertThat(administrator.attributes("ks_app")).isEmpty();
  }

  /**
   * O administrador membro de {@code pg_monitor} executa {@code pg_ls_waldir()} sem poder repassar
   * o direito: o {@code GRANT} da V8 avisa, não concede e não falha, e a conferência seguinte pega.
   * Depois da concessão direta ao papel, a mesma migração passa.
   */
  @Test
  void grantThatOnlyWarnsIsCaughtByTheCheckNamingTheMissingRight() throws SQLException {
    administrator.superuser(
        ONE,
        "REVOKE EXECUTE ON FUNCTION pg_catalog.pg_ls_waldir() FROM " + administrator.name(),
        "GRANT pg_monitor TO " + administrator.name());

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains("role ks_maintainer lacks EXECUTE on pg_ls_waldir();")
                .doesNotContain("pg_switch_wal", "pg_checkpoint"));
    assertThat(appliedVersions(ONE)).endsWith("8");

    administrator.superuser(
        ONE, "GRANT EXECUTE ON FUNCTION pg_catalog.pg_ls_waldir() TO ks_maintainer");
    migrate(ONE);
    assertThat(pendingMigrations(ONE)).isZero();
  }

  /** O {@code ADMIN} sem {@code INHERIT} nem {@code SET} basta para a V8 e não dá o CHECKPOINT. */
  @Test
  void administratorPassesCheckpointOnWithoutBeingAbleToRunIt() throws SQLException {
    migrate(ONE);

    assertThat(
            administrator.query(
                "postgres",
                "SELECT m.rolname || ' admin=' || a.admin_option || ' inherit=' || a.inherit_option"
                    + " || ' set=' || a.set_option FROM pg_auth_members a"
                    + " JOIN pg_roles m ON m.oid = a.member"
                    + " WHERE a.roleid = 'pg_checkpoint'::regrole ORDER BY 1"))
        .containsExactly(
            "ks_maintainer admin=false inherit=true set=true",
            administrator.name() + " admin=true inherit=false set=false");
    assertThatThrownBy(() -> administrator.run(ONE, "CHECKPOINT"))
        .hasMessageContaining("permission denied to execute CHECKPOINT command");
  }

  @Test
  void administratorWithoutAdminOverCheckpointFailsNamingIt() throws SQLException {
    administrator.superuser("postgres", "REVOKE pg_checkpoint FROM " + administrator.name());

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains("permission denied to grant role \"pg_checkpoint\""));
  }

  /** A conferência olha o direito, não quem o deu: cada um que some depois da V8 é nomeado. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          REVOKE EXECUTE ON FUNCTION pg_catalog.pg_switch_wal() | EXECUTE on pg_switch_wal()
          REVOKE EXECUTE ON FUNCTION pg_catalog.pg_ls_waldir()  | EXECUTE on pg_ls_waldir()
          REVOKE pg_checkpoint                                  | membership in pg_checkpoint
          """)
  void checkNamesEachMissingRight(String revoke, String missing) throws SQLException {
    administrator.flyway(ONE, LOCATION).target("8").load().migrate();
    administrator.run(ONE, revoke + " FROM ks_maintainer");

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains("role ks_maintainer lacks " + missing + ";"));
  }

  // Catálogo, sobre um banco migrado pelo mesmo tipo de administrador

  @Nested
  class KeystoreCatalog extends KeystoreMigrationIT {
    @Override
    KeystorePostgres migrated(PostgreSQLContainer container) throws SQLException {
      return KeystorePostgres.migrateAsManagedAdministrator(container);
    }
  }

  // Apoio

  private static void migrate(String database) {
    administrator.flyway(database, LOCATION).load().migrate();
  }

  private static int pendingMigrations(String database) {
    return administrator.flyway(database, LOCATION).load().info().pending().length;
  }

  private static List<String> appliedVersions(String database) throws SQLException {
    return administrator.query(
        database,
        "SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL"
            + " ORDER BY installed_rank");
  }
}
