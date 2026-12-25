package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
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
 * banco, com {@code CREATEROLE} e {@code BYPASSRLS} e sem {@code CREATEDB}, como num PostgreSQL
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
    administrator.cleanUp(List.of(), "bait_");
    administrator.createDatabase(ONE);
    administrator.createDatabase(TWO);
  }

  // A cadeia

  @Test
  void theWholeChainFinishesInTwoDatabasesOfTheSameCluster() throws SQLException {
    assertThat(administrator.attributes(administrator.name()))
        .as("o guia pede só CREATEROLE e BYPASSRLS")
        .isEqualTo(
            "login=true super=false createdb=false createrole=true replication=false"
                + " bypassrls=true");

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

  // Papéis criados por um superusuário

  /** Papéis que a aplicação usa para conectar, em que uma migração grava os prazos da sessão. */
  private static final List<String> RUNTIME_ROLES =
      List.of("app_api", "app_ops", "app_seal", "app_validator", "app_worker");

  /** Os papéis criados por um superusuário, com as filiações do guia nos papéis donos. */
  private static void rolesOfASuperuser() throws SQLException {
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
  }

  private static List<String> rolesWithAnAdmin() throws SQLException {
    return administrator.query(
        "postgres",
        "SELECT r.rolname FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.roleid"
            + " WHERE starts_with(r.rolname, 'app_') AND m.admin_option ORDER BY 1");
  }

  /**
   * Os papéis já existem, com os atributos certos, e quem migra recebeu as concessões do guia: a
   * cadeia termina com o {@code ADMIN} só sobre os papéis de runtime, o que prova que nenhum {@code
   * ALTER ROLE} e nenhum {@code GRANT} de papel foi emitido para os outros.
   */
  @Test
  void rolesCreatedByASuperuserPassWithTheGrantsOfTheGuide() throws SQLException {
    rolesOfASuperuser();
    administrator.superuser(
        "postgres",
        "GRANT "
            + String.join(", ", RUNTIME_ROLES)
            + " TO "
            + administrator.name()
            + " WITH ADMIN TRUE, SET FALSE, INHERIT FALSE");

    migrate(ONE);

    assertThat(pendingMigrations(ONE)).isZero();
    assertThat(rolesWithAnAdmin()).containsExactlyElementsOf(RUNTIME_ROLES);
    for (String role : LOGIN_ROLES) {
      assertThat(administrator.attributes(role)).as(role).isEqualTo(LOGIN_ONLY);
    }
  }

  /** O papel que já tem os prazos dispensa a concessão: a migração só grava o que difere. */
  @Test
  void rolesThatAlreadyHaveTheTimeoutsPassWithoutAdminOverThem() throws SQLException {
    rolesOfASuperuser();
    Map<String, String> statementTimeouts =
        Map.of(
            "app_api", "10s",
            "app_worker", "30s",
            "app_seal", "10s",
            "app_validator", "2s",
            "app_ops", "60s");
    for (String role : RUNTIME_ROLES) {
      administrator.superuser(
          "postgres",
          "ALTER ROLE " + role + " SET statement_timeout = '" + statementTimeouts.get(role) + "'",
          "ALTER ROLE " + role + " SET idle_in_transaction_session_timeout = '30s'");
    }

    migrate(ONE);

    assertThat(pendingMigrations(ONE)).isZero();
    assertThat(rolesWithAnAdmin()).isEmpty();
  }

  /**
   * Sem a concessão, a recusa nomeia todos os papéis em que ela falta, e nada fica gravado. O
   * comando do {@code HINT}, rodado como veio, basta para a cadeia terminar.
   */
  @Test
  void runtimeRolesWithoutAdminAreRefusedNamingAllOfThem() throws SQLException {
    rolesOfASuperuser();

    Throwable refusal = catchThrowable(() -> migrate(ONE));
    assertThat(ManagedAdministrator.messages(refusal))
        .contains(
            administrator.name()
                + " has no ADMIN OPTION on"
                + " app_api, app_worker, app_seal, app_validator, app_ops;");
    assertThat(rolesWithASetting()).isEmpty();

    String command = ManagedAdministrator.grantOfTheHint(refusal);
    assertThat(command)
        .isEqualTo(
            "GRANT app_api, app_worker, app_seal, app_validator, app_ops TO "
                + administrator.name()
                + " WITH ADMIN TRUE, SET FALSE, INHERIT FALSE");
    administrator.superuser("postgres", command);
    migrate(ONE);
    assertThat(pendingMigrations(ONE)).isZero();
    assertThat(rolesWithASetting()).containsExactlyElementsOf(RUNTIME_ROLES);
  }

  /** Um papel só, criado por outro administrador, para a cadeia até a concessão. */
  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal", "app_validator", "app_ops"})
  void oneRoleOfAnotherAdministratorIsRefusedUntilTheGrant(String role) throws SQLException {
    administrator.superuser("postgres", "CREATE ROLE " + role + " LOGIN");

    assertThatThrownBy(() -> migrate(ONE))
        .satisfies(failure ->
            assertThat(ManagedAdministrator.messages(failure))
                .contains(" has no ADMIN OPTION on " + role + ";"));
    assertThat(rolesWithASetting()).isEmpty();

    administrator.superuser(
        "postgres",
        "GRANT "
            + role
            + " TO "
            + administrator.name()
            + " WITH ADMIN TRUE, SET FALSE, INHERIT FALSE");
    migrate(ONE);
    assertThat(pendingMigrations(ONE)).isZero();
    assertThat(rolesWithASetting()).containsExactlyElementsOf(RUNTIME_ROLES);
  }

  private static List<String> rolesWithASetting() throws SQLException {
    return administrator.query(
        "postgres",
        "SELECT DISTINCT r.rolname FROM pg_db_role_setting s JOIN pg_roles r ON r.oid = s.setrole"
            + " WHERE starts_with(r.rolname, 'app_') ORDER BY 1");
  }

  /**
   * Sem a filiação no papel que o superusuário criou, a recusa é a do PostgreSQL, que nomeia o
   * papel.
   */
  @ParameterizedTest
  @CsvSource({"app_migrator, LOGIN", "app_bootstrap, BYPASSRLS", "app_queue, NOLOGIN"})
  void ownerRoleCreatedByASuperuserNeedsTheGrantFirst(String role, String attributes)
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

  /** A recusa do PostgreSQL é a mesma para os dois; o detalhe diz o atributo que falta. */
  @ParameterizedTest
  @ValueSource(strings = {"CREATEROLE", "BYPASSRLS"})
  void administratorWithoutOneOfItsAttributesFailsAndLeavesNothingBehind(String attribute)
      throws SQLException {
    administrator.superuser("postgres", "ALTER ROLE " + administrator.name() + " NO" + attribute);
    try {
      assertThatThrownBy(() -> migrate(ONE))
          .satisfies(failure ->
              assertThat(ManagedAdministrator.messages(failure))
                  .contains("permission denied to create role")
                  .contains("Only roles with the " + attribute + " attribute may create roles"));
    } finally {
      administrator.superuser("postgres", "ALTER ROLE " + administrator.name() + " " + attribute);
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

  // Credencial do administrador vazada

  /**
   * Com o administrador desativado, o intruso segue conectado por um papel que criou e como {@code
   * app_migrator}, cuja senha ele trocou. O teste roda os comandos do guia na ordem do guia, e o
   * intruso tenta religar o outro papel depois de cada um. No fim ele não tem sessão nem senha, os
   * papéis dele saíram, a tabela que ele tomou ficou, e a aplicação reconecta com a senha nova.
   * Quem limpa é um superusuário ou o próprio administrador, reativado.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theGuideRemovesTheIntruderOfALeakedCredential(boolean bySuperuser) throws Exception {
    migrate(ONE);
    String leaked = MigratedPostgres.generatedPassword();
    String renewed = MigratedPostgres.generatedPassword();
    administrator.run(
        ONE,
        "CREATE ROLE bait_intruder LOGIN CREATEROLE BYPASSRLS PASSWORD '" + leaked + "'",
        "GRANT app_migrator TO bait_intruder",
        "ALTER ROLE app_migrator PASSWORD '" + leaked + "'",
        "ALTER ROLE app_api PASSWORD '" + leaked + "'");
    Iterator<String> guide = leakedCredentialCommands().iterator();
    String list = guide.next();
    administrator.superuser("postgres", "ALTER ROLE " + administrator.name() + " NOLOGIN");
    try (Connection intruder = connect("bait_intruder", leaked);
        Connection owner = connect("app_migrator", leaked);
        Connection application = connect("app_api", leaked);
        Statement byIntruder = intruder.createStatement();
        Statement byOwner = owner.createStatement();
        Statement byApplication = application.createStatement()) {
      assertThatThrownBy(() -> administrator.connect(ONE)).hasMessageContaining("not permitted");
      byIntruder.execute("SELECT count(*) FROM public.api_credential");
      byIntruder.execute("CREATE ROLE bait_second LOGIN PASSWORD '" + leaked + "'");
      byIntruder.execute("ALTER TABLE public.operator OWNER TO bait_intruder");
      byIntruder.execute("CREATE TABLE public.bait_table (id integer)");
      byIntruder.execute("SET lock_timeout = '300ms'");

      assertThat(unexpectedRoles(list))
          .filteredOn(role -> role.startsWith("bait_"))
          .containsExactlyInAnyOrder(
              "bait_intruder | t | BYPASSRLS, CREATEROLE | {app_migrator,bait_second} | {"
                  + administrator.name()
                  + "}",
              "bait_second | t |  | {} | {bait_intruder}");

      if (!bySuperuser) {
        administrator.superuser("postgres", "ALTER ROLE " + administrator.name() + " LOGIN");
      }
      try (Connection cleaner =
              bySuperuser
                  ? connect(POSTGRES.getUsername(), POSTGRES.getPassword())
                  : administrator.connect(ONE);
          Statement cleaning = cleaner.createStatement()) {
        String disable = strangers(guide.next());
        String endStrangers = strangers(guide.next());
        String endApplication = guide.next();
        String owned = guide.next();
        String remove = guide.next();
        String inheritStranger = guide.next();
        String inheritApplication = guide.next();
        String giveBack = guide.next();
        if (!bySuperuser) {
          cleaning.execute(inheritStranger.replace("papel_estranho", "bait_intruder"));
          cleaning.execute(inheritStranger.replace("papel_estranho", "bait_second"));
          cleaning.execute(inheritApplication);
        }

        for (String command : (disable + endStrangers).split(";")) {
          if (!command.isBlank()) {
            cleaning.execute(command);
            tryToEnableAgain(byIntruder, "bait_second");
          }
        }
        assertThatThrownBy(() -> byIntruder.execute("SELECT 1")).isInstanceOf(SQLException.class);
        for (String role : List.of("bait_intruder", "bait_second")) {
          assertThat(administrator.attributes(role)).as(role).startsWith("login=false");
          assertThatThrownBy(() -> connect(role, leaked)).hasMessageContaining("not permitted");
        }

        for (String role : List.of("app_migrator", "app_api")) {
          cleaning.execute("ALTER ROLE " + role + " PASSWORD '" + renewed + "'");
        }
        // Senha nova, sessão velha: o intruso ainda age como dono das tabelas.
        byOwner.execute("SELECT count(*) FROM public.api_credential");
        byOwner.execute(
            "CREATE FUNCTION public.bait_function() RETURNS integer"
                + " LANGUAGE sql SECURITY DEFINER AS 'SELECT 1'");
        cleaning.execute(endApplication);
        for (Statement session : List.of(byOwner, byApplication)) {
          assertThatThrownBy(() -> session.execute("SELECT count(*) FROM public.organization"))
              .isInstanceOf(SQLException.class);
        }
        assertThatThrownBy(() -> connect("app_migrator", leaked))
            .hasMessageContaining("password authentication failed");
        connect("app_api", renewed).close();
        if (!bySuperuser) {
          cleaning.execute(giveBack);
        }

        assertThat(administrator.query(ONE, owned.replace("papel_estranho", "bait_intruder")))
            .containsExactlyInAnyOrder("table operator", "table bait_table");
        cleaning.execute("ALTER TABLE public.operator OWNER TO app_migrator");
        for (String role : List.of("bait_second", "bait_intruder")) {
          cleaning.execute(remove.replace("papel_estranho", role));
        }
      }
    } finally {
      administrator.superuser("postgres", "ALTER ROLE " + administrator.name() + " LOGIN");
    }

    assertThat(unexpectedRoles(list))
        .singleElement()
        .asString()
        .startsWith(administrator.name() + " | ");
    assertThat(tableExists(ONE, "public.operator")).isTrue();
    assertThat(tableExists(ONE, "public.bait_table")).isFalse();
    try (Connection admin = connect(POSTGRES.getUsername(), POSTGRES.getPassword())) {
      assertThat(RoleCatalog.membersOf(admin, administrator.name(), "app_"))
          .extracting(member -> member.substring(0, member.indexOf(' ')))
          .containsExactly("app_bootstrap", "app_migrator", "app_queue");
    }
  }

  /** O criador fica por último, que é a ordem que mais o favorece. */
  private static String strangers(String commands) {
    return commands
        .replace("outro_papel_estranho", "bait_intruder")
        .replace("papel_estranho", "bait_second");
  }

  /** Recusada, parada na trava ou com a sessão já encerrada, a tentativa não muda nada. */
  private static void tryToEnableAgain(Statement intruder, String role) {
    try {
      intruder.execute("ALTER ROLE " + role + " LOGIN");
    } catch (SQLException refused) {
      assertThat(refused.getSQLState()).isIn("42501", "55P03", "57P01", "08006", "08003");
    }
  }

  /**
   * Os blocos SQL da seção do guia, em ordem: listar, desativar os estranhos, encerrar as sessões
   * deles, encerrar as da aplicação, ver o que o papel possui e remover. Os três últimos são do
   * administrador sem superusuário: herdar o estranho, herdar os da aplicação e devolver.
   */
  private static List<String> leakedCredentialCommands() throws IOException {
    String guide =
        Files.readString(
            Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
                .toAbsolutePath()
                .getParent()
                .resolve("docs/dev/implantacao-das-migracoes.md"));
    String section = guide.substring(guide.indexOf("\n### Suspeita de vazamento da credencial\n"));
    List<String> blocks =
        Pattern.compile("(?s)```sql\n(.*?)```")
            .matcher(section.substring(0, section.indexOf("\n## ")))
            .results()
            .map(block -> block.group(1))
            .toList();
    assertThat(blocks).hasSize(9);
    return blocks;
  }

  private static List<String> unexpectedRoles(String query) throws SQLException {
    return administrator.query(
        "postgres",
        "SELECT concat_ws(' | ', papel, conecta, atributos, membro_de::text, criado_por::text)"
            + " FROM ("
            + query.strip().replace(";", "")
            + ") AS papeis WHERE NOT esperado");
  }

  private static Connection connect(String user, String password) throws SQLException {
    return DriverManager.getConnection(MigratedPostgres.jdbcUrlOf(POSTGRES, ONE), user, password);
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
