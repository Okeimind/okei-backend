package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.ops.internal.guard.MainTriggerExpectations;
import io.github.okeimind.ops.internal.guard.MainTriggerGuard;
import io.github.okeimind.ops.internal.guard.MainTriggerGuard.Finding;
import io.github.okeimind.ops.internal.guard.MainTriggerGuard.Item;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Todo gatilho de {@code public} que não é interno do sistema está na lista que o {@code worker}
 * confere ou na de exceção daqui. O gatilho que uma migração cria sem entrar em nenhuma reprova com
 * o nome e a tabela, e a entrada que não existe mais no banco também.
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
  static void migrate() {
    database = MigratedPostgres.migrate(POSTGRES);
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

  @Test
  void everyTriggerOfTheMigratedDatabaseIsInAListAndNoEntryIsLeftOver() throws SQLException {
    assertThat(MainTriggerExpectations.names()).hasSize(25);
    assertThat(problems(MainTriggerExpectations.names(), EXCEPTIONS)).isEmpty();
  }

  @Test
  void aNewTriggerOutsideTheListsFailsWithItsNameAndTable() throws SQLException {
    execute(FUNCTION, NEW_TRIGGER);

    assertThat(problems(MainTriggerExpectations.names(), EXCEPTIONS))
        .containsExactly("not in any list: " + NEW_NAME);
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

  /** O gatilho novo numa tabela da lista também aparece na conferência do {@code worker}. */
  @Test
  void theRuntimeCheckFlagsANewTriggerOnATableOfTheListOnly() throws SQLException {
    PGSimpleDataSource worker = new PGSimpleDataSource();
    worker.setUrl(url);
    worker.setUser("app_worker");
    worker.setPassword(database.passwordOf("app_worker"));
    MainTriggerGuard guard = new MainTriggerGuard(worker, new SimpleMeterRegistry());

    execute(FUNCTION, NEW_TRIGGER);
    assertThat(guard.verify()).as("organization não tem gatilho na lista").isEmpty();

    execute(NEW_TRIGGER.replace("public.organization", "public.file"));
    assertThat(guard.verify()).containsExactly(new Finding("file", Item.TRIGGER));
  }
}
