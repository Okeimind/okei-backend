package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.ops.internal.guard.MainTriggerExpectations;
import io.github.okeimind.ops.internal.guard.MainTriggerGuard;
import io.github.okeimind.ops.internal.guard.MainTriggerGuard.Finding;
import io.github.okeimind.ops.internal.guard.MainTriggerGuard.Item;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Todo gatilho de {@code public} que não é interno do sistema está na lista que o {@code worker}
 * confere ou na de exceção daqui. O gatilho que uma migração cria sem entrar em nenhuma reprova com
 * o nome e a tabela, e a entrada que não existe mais no banco também. A função de {@code public}
 * que as dos gatilhos chamam, em qualquer salto, está na lista. Nenhuma tabela tem regra, e nenhum
 * papel da aplicação, nem quem migra, pode pôr a sessão em réplica.
 */
@Testcontainers
class MainTriggerCatalogIT {

  /**
   * Gatilhos que a conferência em execução não precisa vigiar, como {@code gatilho on tabela}, com
   * o motivo. Nenhum hoje.
   */
  private static final Map<String, String> EXCEPTIONS = Map.of();

  private static final String FUNCTION =
      "CREATE FUNCTION public.does_nothing() RETURNS trigger LANGUAGE plpgsql"
          + " AS $$ BEGIN RETURN NULL; END; $$";
  private static final String NEW_TRIGGER =
      "CREATE TRIGGER new_rule AFTER INSERT ON public.organization"
          + " FOR EACH ROW EXECUTE FUNCTION public.does_nothing()";
  private static final String NEW_NAME = "new_rule on organization";

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final AtomicInteger DATABASES = new AtomicInteger();

  private static MigratedPostgres database;
  private String url;

  @BeforeAll
  static void migrate() throws SQLException {
    database = MigratedPostgres.migrateAsManagedAdministrator(POSTGRES);
  }

  @BeforeEach
  void disposableDatabase() throws SQLException {
    url = database.createDatabase("okei_triggers_" + DATABASES.incrementAndGet());
    database.migrateDatabase(url);
  }

  private void execute(String... statements) throws SQLException {
    try (Connection admin =
            DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement statement = admin.createStatement()) {
      for (String sql : statements) {
        statement.execute(sql);
      }
    }
  }

  /** O que reprova no banco do teste contra a lista e as exceções dadas. */
  private List<String> problems(Set<String> list, Map<String, String> exceptions)
      throws SQLException {
    Set<String> catalog;
    try (Connection admin =
        DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword())) {
      catalog =
          new TreeSet<>(
              EnvelopeFixtures.strings(
                  admin,
                  "SELECT t.tgname || ' on ' || c.relname FROM pg_catalog.pg_trigger t"
                      + " JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid"
                      + " WHERE c.relnamespace = 'public'::regnamespace AND NOT t.tgisinternal"));
    }
    List<String> problems = new ArrayList<>();
    for (String trigger : catalog) {
      if (!list.contains(trigger) && !exceptions.containsKey(trigger)) {
        problems.add("not in any list: " + trigger);
      }
    }
    for (String entry : new TreeSet<>(list)) {
      if (!catalog.contains(entry)) {
        problems.add("unused in the list: " + entry);
      }
    }
    exceptions.forEach((entry, reason) -> {
      if (!catalog.contains(entry)) {
        problems.add("unused exception: " + entry);
      }
      if (reason.isBlank()) {
        problems.add("exception without a reason: " + entry);
      }
    });
    return problems;
  }

  /** Os gatilhos do banco do teste, cada um como a linha dele em {@code TRIGGERS}. */
  private static final String TRIGGER_LINES =
      """
      SELECT concat_ws(' | ', c.relname, t.tgname,
               concat_ws(' ',
                 CASE WHEN t.tgconstraint <> 0 THEN 'CONSTRAINT' END,
                 CASE WHEN t.tgtype & 2 <> 0 THEN 'BEFORE'
                      WHEN t.tgtype & 64 <> 0 THEN 'INSTEAD OF' ELSE 'AFTER' END,
                 CASE WHEN t.tgtype & 1 <> 0 THEN 'ROW' ELSE 'STATEMENT' END,
                 CASE WHEN t.tgtype & 4 <> 0 THEN 'INSERT' END,
                 CASE WHEN t.tgtype & 8 <> 0 THEN 'DELETE' END,
                 CASE WHEN t.tgtype & 16 <> 0 THEN 'UPDATE' END,
                 CASE WHEN t.tgtype & 32 <> 0 THEN 'TRUNCATE' END,
                 CASE WHEN t.tgdeferrable THEN 'DEFERRABLE' END,
                 CASE WHEN t.tginitdeferred THEN 'INITIALLY DEFERRED' END,
                 CASE WHEN t.tgqual IS NOT NULL OR t.tgnargs <> 0
                        OR cardinality(t.tgattr::int2[]) <> 0 THEN 'CONDITIONAL' END),
               p.pronamespace::regnamespace || '.' || p.proname || '()', t.tgenabled)
        FROM pg_trigger t
        JOIN pg_class c ON c.oid = t.tgrelid
        JOIN pg_proc p ON p.oid = t.tgfoid
       WHERE c.relnamespace = 'public'::regnamespace AND NOT t.tgisinternal
       ORDER BY 1
      """;

  /** As funções de {@code public}, cada uma como a linha dela em {@code FUNCTIONS}. */
  private static final String FUNCTION_LINES =
      """
      SELECT p.proname || '(' || oidvectortypes(p.proargtypes) || ') | '
               || encode(sha256(convert_to(pg_get_functiondef(p.oid), 'UTF8')), 'hex') || ' | '
               || CASE WHEN p.prosecdef THEN 'DEFINER' ELSE 'INVOKER' END || ' | '
               || coalesce(array_to_string(p.proconfig, ' + '), 'sem search_path fixo') || ' | '
               || pg_get_userbyid(p.proowner)
        FROM pg_proc p
       WHERE p.pronamespace = 'public'::regnamespace AND p.prokind <> 'a'
       ORDER BY 1
      """;

  private List<String> lines(String sql) throws SQLException {
    try (Connection admin =
        DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword())) {
      return EnvelopeFixtures.strings(admin, sql);
    }
  }

  /** O nome da função de uma linha de {@code FUNCTIONS}. */
  private static String functionOf(String line) {
    return line.substring(0, line.indexOf('('));
  }

  /** O que falta na lista, com as linhas prontas, para quem criou um gatilho numa migração. */
  private String whatToAdd() throws SQLException {
    List<String> triggers =
        lines(TRIGGER_LINES).stream()
            .filter(line -> !MainTriggerExpectations.triggerLines().contains(line))
            .toList();
    Set<String> executed = new TreeSet<>();
    Set<String> tables = new TreeSet<>();
    for (String line : triggers) {
      String[] cells = line.split(" \\| ");
      tables.add(cells[0]);
      executed.add(cells[3].substring(cells[3].indexOf('.') + 1, cells[3].indexOf('(')));
    }
    MainTriggerExpectations.names()
        .forEach(name -> tables.remove(name.substring(name.indexOf(" on ") + 4)));
    List<String> functions =
        lines(FUNCTION_LINES).stream()
            .filter(line -> executed.contains(functionOf(line)))
            .filter(line -> !MainTriggerExpectations.functionLines().contains(line))
            .toList();
    return """

    O gatilho criado por uma migração entra na lista no mesmo commit. As linhas, como o banco as escreve:
    1. em MainTriggerExpectations.TRIGGERS, e como trigger(...) em MainTriggers.TRIGGERS:
    %s
    2. em MainTriggerExpectations.FUNCTIONS, e como function(...) em MainTriggers.FUNCTIONS:
    %s
    3. tabela nova, em MainTriggerExpectations.TABLES e nas duas tabelas do guia: %s
    4. as contagens de gatilhos, tabelas, funções e séries: MainTriggersTest, MainTriggerCatalogIT, \
    MainTriggerGuardMetricsTest, MainTriggerGuardDocsTest, o guia e o README
    O guia é docs/dev/gatilhos-do-banco.md, seção "Como mudar um gatilho ou uma função da lista".
    """
        .formatted(
            triggers.isEmpty() ? "nenhuma" : String.join("\n", triggers),
            functions.isEmpty() ? "nenhuma" : String.join("\n", functions),
            tables.isEmpty() ? "nenhuma" : String.join(", ", tables));
  }

  @Test
  void everyTriggerOfTheMigratedDatabaseIsInAListAndNoEntryIsLeftOver() throws SQLException {
    assertThat(problems(MainTriggerExpectations.names(), EXCEPTIONS)).as(whatToAdd()).isEmpty();
    assertThat(MainTriggerExpectations.names()).hasSize(27);
  }

  /** As linhas que a falha manda acrescentar são as que a lista tem dos gatilhos de hoje. */
  @Test
  void theLinesWrittenFromTheCatalogAreTheOnesOfTheList() throws SQLException {
    assertThat(lines(TRIGGER_LINES))
        .containsExactlyInAnyOrderElementsOf(MainTriggerExpectations.triggerLines());
    assertThat(
            lines(FUNCTION_LINES).stream()
                .filter(line -> MainTriggerExpectations.functionNames().contains(functionOf(line))))
        .containsExactlyInAnyOrderElementsOf(MainTriggerExpectations.functionLines());
    assertThat(whatToAdd()).contains("TRIGGERS:\nnenhuma\n", "FUNCTIONS:\nnenhuma\n");
  }

  @Test
  void aNewTriggerOutsideTheListsFailsWithItsNameAndTable() throws SQLException {
    execute(FUNCTION, NEW_TRIGGER);

    assertThat(problems(MainTriggerExpectations.names(), EXCEPTIONS))
        .containsExactly("not in any list: " + NEW_NAME);
    assertThat(whatToAdd())
        .contains("\norganization | new_rule | AFTER ROW INSERT | public.does_nothing() | O\n")
        .containsPattern(
            "\ndoes_nothing\\(\\) \\| [0-9a-f]{64} \\| INVOKER \\| sem search_path fixo")
        .contains("nas duas tabelas do guia: organization\n");
  }

  @Test
  void aNewConstraintTriggerOutsideTheListsFailsToo() throws SQLException {
    execute(
        FUNCTION,
        "CREATE CONSTRAINT TRIGGER new_rule AFTER INSERT ON public.organization"
            + " DEFERRABLE INITIALLY DEFERRED"
            + " FOR EACH ROW EXECUTE FUNCTION public.does_nothing()");

    assertThat(problems(MainTriggerExpectations.names(), EXCEPTIONS))
        .containsExactly("not in any list: " + NEW_NAME);
  }

  @Test
  void aTriggerInTheExceptionListPassesOnlyWithAReason() throws SQLException {
    execute(FUNCTION, NEW_TRIGGER);

    assertThat(
            problems(
                MainTriggerExpectations.names(), Map.of(NEW_NAME, "não impõe regra de segurança")))
        .isEmpty();
    assertThat(problems(MainTriggerExpectations.names(), Map.of(NEW_NAME, " ")))
        .containsExactly("exception without a reason: " + NEW_NAME);
  }

  @Test
  void anEntryThatNoLongerExistsFailsInBothLists() throws SQLException {
    Set<String> list = new TreeSet<>(MainTriggerExpectations.names());
    list.add("removed_rule on envelope");

    assertThat(problems(list, Map.of("removed_exception on file", "motivo")))
        .containsExactly(
            "unused in the list: removed_rule on envelope",
            "unused exception: removed_exception on file");
  }

  private MainTriggerGuard guard() throws SQLException {
    PGSimpleDataSource worker = new PGSimpleDataSource();
    worker.setUrl(url);
    worker.setUser("app_worker");
    worker.setPassword(database.passwordOf("app_worker"));
    return new MainTriggerGuard(worker, new SimpleMeterRegistry());
  }

  /** O gatilho novo numa tabela da lista também aparece na conferência do {@code worker}. */
  @Test
  void theRuntimeCheckFlagsANewTriggerOnATableOfTheListOnly() throws SQLException {
    MainTriggerGuard guard = guard();

    execute(FUNCTION, NEW_TRIGGER);
    assertThat(guard.verify()).as("organization não tem gatilho na lista").isEmpty();

    execute(NEW_TRIGGER.replace("public.organization", "public.file"));
    assertThat(guard.verify()).containsExactly(new Finding("file", Item.TRIGGER));
  }

  // Funções chamadas

  /** O que reprova entre as chamadas dos corpos do banco do teste e a lista dada. */
  private List<String> callProblems(Set<String> listed) throws SQLException {
    Map<String, String> bodies = new TreeMap<>();
    try (Connection admin =
            DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT p.proname, string_agg(p.prosrc"
                    + " || coalesce(pg_get_function_sqlbody(p.oid), ''), ' ')"
                    + " FROM pg_proc p WHERE p.pronamespace = 'public'::regnamespace"
                    + " GROUP BY p.proname")) {
      while (result.next()) {
        bodies.put(result.getString(1), result.getString(2));
      }
    }
    return MainTriggerExpectations.callProblems(
        bodies, MainTriggerExpectations.triggerFunctionNames(), listed);
  }

  private static Set<String> listAnd(String... names) {
    Set<String> list = new TreeSet<>(MainTriggerExpectations.functionNames());
    list.addAll(List.of(names));
    return list;
  }

  private static String called(String name, String body) {
    return "CREATE FUNCTION public."
        + name
        + "() RETURNS void LANGUAGE plpgsql AS $$ BEGIN "
        + body
        + " END; $$";
  }

  /** O corpo novo de uma função de gatilho da lista. */
  private static String fileGuard(String body) {
    return "CREATE OR REPLACE FUNCTION public.file_guard() RETURNS trigger LANGUAGE plpgsql"
        + " SET search_path = pg_catalog, pg_temp AS $$ BEGIN "
        + body
        + " RETURN NEW; END; $$";
  }

  @Test
  void everyFunctionCalledByTheTriggerFunctionsIsInTheListAndNoneIsLeftOver() throws SQLException {
    assertThat(callProblems(MainTriggerExpectations.functionNames()))
        .as(
            "a função chamada entra em FUNCTIONS e CALLERS de MainTriggerExpectations, e como"
                + " called(...) em FUNCTIONS e em CALLS de MainTriggers; a linha de cada função de"
                + " public fora da lista:%n%s",
            String.join(
                "\n",
                lines(FUNCTION_LINES).stream()
                    .filter(line -> !MainTriggerExpectations.functionLines().contains(line))
                    .toList()))
        .isEmpty();
    assertThat(MainTriggerExpectations.functionNames()).hasSize(19);
  }

  @Test
  void aCalledFunctionOutsideTheListFailsWithBothNames() throws SQLException {
    Set<String> withoutTheTransitions = listAnd();
    withoutTheTransitions.remove("status_transition_allowed");
    assertThat(callProblems(withoutTheTransitions))
        .containsExactlyInAnyOrder(
            "document_guard calls status_transition_allowed, which is not in the list",
            "envelope_guard calls status_transition_allowed, which is not in the list",
            "signer_guard calls status_transition_allowed, which is not in the list",
            "signing_link_guard calls status_transition_allowed, which is not in the list");

    execute(called("first_hop", ""), fileGuard("PERFORM public.first_hop();"));
    assertThat(callProblems(listAnd()))
        .containsExactly("file_guard calls first_hop, which is not in the list");
  }

  @Test
  void aFunctionTwoHopsAwayFailsToo() throws SQLException {
    execute(
        called("second_hop", ""),
        called("first_hop", "PERFORM public.second_hop();"),
        fileGuard("PERFORM public.first_hop();"));

    assertThat(callProblems(listAnd("first_hop")))
        .containsExactly("first_hop calls second_hop, which is not in the list");
    assertThat(callProblems(listAnd("first_hop", "second_hop"))).isEmpty();
  }

  /** A busca é pelo nome: acusa também o que não é chamada. */
  @Test
  void aNameOnlyInACommentIsReportedAsACall() throws SQLException {
    execute(called("first_hop", ""), fileGuard("/* first_hop */"));

    assertThat(callProblems(listAnd()))
        .containsExactly("file_guard calls first_hop, which is not in the list");
  }

  @Test
  void aListedFunctionThatNoTriggerReachesFails() throws SQLException {
    execute(called("first_hop", ""));

    assertThat(callProblems(listAnd("first_hop", "removed_function")))
        .containsExactly("unused in the list: first_hop", "unused in the list: removed_function");
  }

  // Regras

  /** Toda regra de {@code public}, menos a que faz de uma visão uma visão. */
  private List<String> rules() throws SQLException {
    try (Connection admin =
        DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword())) {
      return EnvelopeFixtures.strings(
          admin,
          "SELECT r.rulename || ' on ' || c.relname FROM pg_catalog.pg_rewrite r"
              + " JOIN pg_catalog.pg_class c ON c.oid = r.ev_class"
              + " WHERE c.relnamespace = 'public'::regnamespace"
              + " AND NOT (r.rulename = '_RETURN' AND c.relkind IN ('v', 'm')) ORDER BY 1");
    }
  }

  @Test
  void noTableOfTheMigratedDatabaseHasARule() throws SQLException {
    assertThat(rules()).isEmpty();
    assertThat(guard().verify()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"organization", "parent", "child"})
  void aRuleOnAnyKindOfTableFailsHereAndAtRuntime(String table) throws SQLException {
    execute(
        "CREATE TABLE public.parent (id int) PARTITION BY LIST (id)",
        "CREATE TABLE public.child PARTITION OF public.parent FOR VALUES IN (1)",
        "CREATE RULE any_rule AS ON INSERT TO public." + table + " DO INSTEAD NOTHING");

    assertThat(rules()).containsExactly("any_rule on " + table);
    assertThat(guard().verify()).containsExactly(new Finding("other", Item.RULE));
  }

  /** O nome da regra de uma visão não serve de disfarce: o banco o recusa numa tabela. */
  @Test
  void theDatabaseRefusesTheNameOfTheRuleOfAViewOnATable() throws SQLException {
    assertThat(
            EnvelopeFixtures.sqlState(() ->
                execute(
                    "CREATE RULE \"_RETURN\" AS ON INSERT TO public.organization"
                        + " DO INSTEAD NOTHING")))
        .isEqualTo("42P17");
    execute("CREATE RULE any_rule AS ON INSERT TO public.organization DO INSTEAD NOTHING");
    assertThat(
            EnvelopeFixtures.sqlState(
                () -> execute("ALTER RULE any_rule ON public.organization RENAME TO \"_RETURN\"")))
        .isEqualTo("42P17");
  }

  @Test
  void theRuleOfAViewPasses() throws SQLException {
    execute(
        "CREATE VIEW public.some_view AS SELECT 1 AS id",
        "CREATE MATERIALIZED VIEW public.some_copy AS SELECT 1 AS id");

    assertThat(rules()).isEmpty();
    assertThat(guard().verify()).isEmpty();
  }

  // Papéis

  /** Os papéis do banco principal, escritos aqui; quem migra é somado pelo nome. */
  private static final List<String> ROLES =
      List.of(
          "app_migrator",
          "app_api",
          "app_worker",
          "app_seal",
          "app_validator",
          "app_bootstrap",
          "app_queue",
          "app_ops");

  /** Dos papéis dados, os que são superusuário ou podem mudar o parâmetro ou o padrão dele. */
  private List<String> replicaRoles(String administrator) throws SQLException {
    List<String> found = new ArrayList<>();
    try (Connection admin =
        DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword())) {
      for (String role : ROLES) {
        found.addAll(replicaRole(admin, role));
      }
      found.addAll(replicaRole(admin, administrator));
    }
    return found;
  }

  private static List<String> replicaRole(Connection admin, String role) throws SQLException {
    List<String> flags =
        EnvelopeFixtures.strings(
            admin,
            "SELECT (rolsuper OR has_parameter_privilege(oid, 'session_replication_role',"
                + " 'SET, ALTER SYSTEM'))::text FROM pg_catalog.pg_roles WHERE rolname = ?",
            role);
    assertThat(flags).as("o papel existe: " + role).hasSize(1);
    return flags.contains("true") ? List.of(role) : List.of();
  }

  @Test
  void noRoleOfTheApplicationNorTheAdministratorCanSetTheSessionToReplica() throws SQLException {
    assertThat(replicaRoles(database.migrationUser())).isEmpty();
  }

  /** O superusuário do contêiner prova que a consulta enxerga. */
  @Test
  void aSuperuserIsFound() throws SQLException {
    assertThat(replicaRoles(POSTGRES.getUsername())).containsExactly(POSTGRES.getUsername());
  }

  @ParameterizedTest
  @ValueSource(strings = {"SET", "ALTER SYSTEM"})
  void aRoleWithThePrivilegeIsFound(String privilege) throws SQLException {
    try {
      execute("GRANT " + privilege + " ON PARAMETER session_replication_role TO app_api");
      assertThat(replicaRoles(database.migrationUser())).containsExactly("app_api");
    } finally {
      execute("REVOKE " + privilege + " ON PARAMETER session_replication_role FROM app_api");
    }
  }

  @Test
  void aRoleThatInheritsThePrivilegeTwoHopsAwayIsFound() throws SQLException {
    try {
      execute(
          "CREATE ROLE replica_holder NOLOGIN",
          "CREATE ROLE replica_group NOLOGIN",
          "GRANT SET ON PARAMETER session_replication_role TO replica_holder",
          "GRANT replica_holder TO replica_group",
          "GRANT replica_group TO app_api");
      assertThat(replicaRoles(database.migrationUser())).containsExactly("app_api");
    } finally {
      execute(
          "REVOKE SET ON PARAMETER session_replication_role FROM replica_holder",
          "DROP ROLE replica_holder",
          "DROP ROLE replica_group");
    }
  }

  @Test
  void thePrivilegeGivenToPublicIsFoundInEveryRole() throws SQLException {
    try {
      execute("GRANT SET ON PARAMETER session_replication_role TO PUBLIC");
      assertThat(replicaRoles(database.migrationUser()))
          .hasSize(ROLES.size() + 1)
          .containsAll(ROLES)
          .contains(database.migrationUser());
    } finally {
      execute("REVOKE SET ON PARAMETER session_replication_role FROM PUBLIC");
    }
  }
}
