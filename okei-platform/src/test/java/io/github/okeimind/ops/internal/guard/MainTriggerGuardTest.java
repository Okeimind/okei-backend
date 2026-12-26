package io.github.okeimind.ops.internal.guard;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.ops.internal.guard.MainTriggerGuard.Finding;
import io.github.okeimind.ops.internal.guard.MainTriggerGuard.Item;
import io.github.okeimind.ops.internal.guard.MainTriggers.Trigger;
import io.github.okeimind.ops.internal.guard.SimulatedCatalog.FunctionRow;
import io.github.okeimind.ops.internal.guard.SimulatedCatalog.RoleRow;
import io.github.okeimind.ops.internal.guard.SimulatedCatalog.RuleRow;
import io.github.okeimind.ops.internal.guard.SimulatedCatalog.TriggerRow;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A comparação, atributo por atributo, sobre um catálogo simulado: as migrações passam, e cada
 * mudança sozinha é desvio na tabela e no item dela. O catálogo real está nos testes com contêiner.
 */
class MainTriggerGuardTest {

  private static final String DATABASE_TIME = "control_run_database_time on control_run";

  private final SimulatedCatalog catalog = SimulatedCatalog.migrated();

  private List<Finding> verify() throws SQLException {
    return new MainTriggerGuard(catalog.dataSource(), new SimpleMeterRegistry()).verify();
  }

  @Test
  void theMigratedDefinitionsPass() throws SQLException {
    assertThat(verify()).isEmpty();
    assertThat(catalog.statements).hasSize(4);
  }

  /** Um atributo mudado de cada vez no {@code control_run_database_time}, com o mesmo nome. */
  static Stream<Arguments> changedTriggers() {
    String time = "public.control_run_database_time()";
    String firing = "BEFORE ROW INSERT UPDATE";
    return Stream.of(
        Arguments.of("desligado", firing, time, "D"),
        Arguments.of("só em réplica", firing, time, "R"),
        Arguments.of("sempre, que a migração não pede", firing, time, "A"),
        Arguments.of("outro momento", "AFTER ROW INSERT UPDATE", time, "O"),
        Arguments.of("outro nível", "BEFORE STATEMENT INSERT UPDATE", time, "O"),
        Arguments.of("um evento a menos", "BEFORE ROW INSERT", time, "O"),
        Arguments.of("um evento a mais", "BEFORE ROW INSERT DELETE UPDATE", time, "O"),
        Arguments.of("outra função", firing, "public.control_run_no_removal()", "O"),
        Arguments.of("a de outro esquema", firing, "pg_temp.control_run_database_time()", "O"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("changedTriggers")
  void anyChangedAttributeOfATriggerIsFlaggedOnItsTable(
      String name, String firing, String function, String enabled) throws SQLException {
    catalog.put(new Trigger("control_run", "control_run_database_time", firing, function, enabled));

    assertThat(verify()).containsExactly(new Finding("control_run", Item.TRIGGER));
  }

  @Test
  void aConditionColumnOrArgumentIsFlagged() throws SQLException {
    catalog.triggers.computeIfPresent(
        DATABASE_TIME, (name, row) -> new TriggerRow(row.trigger(), true));

    assertThat(verify()).containsExactly(new Finding("control_run", Item.TRIGGER));
  }

  @ParameterizedTest
  @ValueSource(strings = {"AFTER ROW INSERT", "CONSTRAINT AFTER ROW INSERT DEFERRABLE"})
  void aConstraintTriggerThatIsNoLongerDeferredIsFlagged(String firing) throws SQLException {
    catalog.put(
        new Trigger(
            "audit_event",
            "audit_event_head_covers",
            firing,
            "public.audit_event_head_covers()",
            "O"));

    assertThat(verify()).containsExactly(new Finding("audit_event", Item.TRIGGER));
  }

  @Test
  void aMissingTriggerAndAnExtraOneAreFlagged() throws SQLException {
    catalog.triggers.remove("outbox_event_has_trail on outbox_event");
    catalog.put(new Trigger("envelope", "another", "AFTER ROW INSERT", "public.file_guard()", "O"));

    assertThat(verify())
        .containsExactly(
            new Finding("envelope", Item.TRIGGER), new Finding("outbox_event", Item.TRIGGER));
  }

  static Stream<Arguments> changedFunctions() {
    List<String> config = List.of("search_path=pg_catalog, pg_temp");
    String owner = "app_migrator";
    return Stream.of(
        Arguments.of("SECURITY DEFINER", true, config, owner),
        Arguments.of("sem ajuste", false, List.of(), owner),
        Arguments.of("outro search_path", false, List.of("search_path=public, pg_temp"), owner),
        Arguments.of(
            "um ajuste a mais",
            false,
            List.of("search_path=pg_catalog, pg_temp", "row_security=off"),
            owner),
        Arguments.of("outro dono", false, config, "app_worker"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("changedFunctions")
  void anyChangedAttributeOfAFunctionIsFlagged(
      String name, boolean definer, List<String> config, String owner) throws SQLException {
    catalog.functions.computeIfPresent(
        "control_run_database_time",
        (key, row) -> new FunctionRow(row.signature(), row.definition(), definer, config, owner));

    assertThat(verify()).containsExactly(new Finding("control_run", Item.TRIGGER_FUNCTION));
  }

  /**
   * Cada parte da definição que o banco escreve, mudada sozinha. Todas passavam com o resumo só do
   * corpo; a primeira inverte as transições.
   */
  @ParameterizedTest(name = "{0}: {1}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          p_from text, p_to text | p_to text, p_from text
          p_to text)             | p_to text DEFAULT 'completed'::text)
          p_to text)             | INOUT p_to text)
          RETURNS boolean        | RETURNS SETOF boolean
          LANGUAGE sql           | LANGUAGE plpgsql
          IMMUTABLE              | STABLE
          IMMUTABLE              | IMMUTABLE STRICT
          IMMUTABLE              | IMMUTABLE LEAKPROOF
          IMMUTABLE              | IMMUTABLE PARALLEL SAFE
          IMMUTABLE              | IMMUTABLE COST 1
          SELECT EXISTS          | SELECT NOT EXISTS
          """)
  void anyChangedPartOfTheDefinitionIsFlagged(String original, String changed) throws SQLException {
    catalog.functions.computeIfPresent(
        "status_transition_allowed",
        (key, row) -> {
          assertThat(row.definition()).containsOnlyOnce(original);
          return row.withDefinition(row.definition().replace(original, changed));
        });

    assertThat(verify()).isEqualTo(TABLES_OF_THE_CALLED_FUNCTION);
  }

  /** O banco não tem definição a mostrar da função de agregação com o nome de uma da lista. */
  @Test
  void aFunctionWithoutADefinitionIsFlagged() throws SQLException {
    catalog.functions.computeIfPresent(
        "control_run_database_time", (key, row) -> row.withDefinition(null));

    assertThat(verify()).containsExactly(new Finding("control_run", Item.TRIGGER_FUNCTION));
  }

  /** A mesma função em duas tabelas: as duas ficam sem a regra. */
  @Test
  void aFunctionUsedByTwoTablesIsFlaggedOnBoth() throws SQLException {
    catalog.functions.remove("envelope_content_insert_guard");

    assertThat(verify())
        .containsExactly(
            new Finding("document", Item.TRIGGER_FUNCTION),
            new Finding("signer", Item.TRIGGER_FUNCTION));
  }

  // Função chamada pelas dos gatilhos

  private static final List<Finding> TABLES_OF_THE_CALLED_FUNCTION =
      Stream.of("document", "envelope", "signer", "signing_link")
          .map(table -> new Finding(table, Item.TRIGGER_FUNCTION))
          .toList();

  /** Ela não tem gatilho próprio: o desvio sai em cada tabela cuja guarda a chama. */
  @Test
  void aChangedCalledFunctionIsFlaggedOnEveryTableOfItsCallers() throws SQLException {
    catalog.functions.computeIfPresent(
        "status_transition_allowed", (key, row) -> row.withDefinition(row.definition() + " "));

    assertThat(verify()).isEqualTo(TABLES_OF_THE_CALLED_FUNCTION);
  }

  @Test
  void aMissingCalledFunctionIsFlagged() throws SQLException {
    catalog.functions.remove("status_transition_allowed");

    assertThat(verify()).isEqualTo(TABLES_OF_THE_CALLED_FUNCTION);
  }

  /** Com o mesmo nome e outros argumentos, a chamada pode ir para a segunda. */
  @Test
  void aSecondFunctionWithTheNameOfAListedOneIsFlagged() throws SQLException {
    FunctionRow original = catalog.functions.get("status_transition_allowed");
    catalog.functions.put(
        "second",
        new FunctionRow(
            "status_transition_allowed(text, character varying, text)",
            original.definition(),
            original.definer(),
            original.config(),
            original.owner()));

    assertThat(verify()).isEqualTo(TABLES_OF_THE_CALLED_FUNCTION);
  }

  // Regras

  /** Tabela comum, particionada e partição; o tipo da regra não importa. */
  @ParameterizedTest
  @ValueSource(strings = {"r", "p", "f"})
  void aRuleOnATableOfTheListIsFlaggedOnIt(String kind) throws SQLException {
    catalog.rules.add(new RuleRow("control_run", kind, "any_rule"));

    assertThat(verify()).containsExactly(new Finding("control_run", Item.RULE));
  }

  @Test
  void aRuleOutsideTheListIsFlaggedWithoutTheNameOfTheTable() throws SQLException {
    catalog.rules.add(new RuleRow("organization", "r", "any_rule"));

    assertThat(verify()).containsExactly(new Finding("other", Item.RULE));
  }

  @ParameterizedTest
  @ValueSource(strings = {"v", "m"})
  void theRuleOfAViewPassesAndASecondOneOnItIsFlagged(String kind) throws SQLException {
    catalog.rules.add(new RuleRow("some_view", kind, "_RETURN"));
    assertThat(verify()).isEmpty();

    catalog.rules.add(new RuleRow("some_view", kind, "any_rule"));
    assertThat(verify()).containsExactly(new Finding("other", Item.RULE));
  }

  @Test
  void aRuleWithTheNameOfTheOneOfAViewOnATableIsFlagged() throws SQLException {
    catalog.rules.add(new RuleRow("control_run", "r", "_RETURN"));

    assertThat(verify()).containsExactly(new Finding("control_run", Item.RULE));
  }

  // Papéis

  @ParameterizedTest(name = "superusuário {0}, privilégio no parâmetro {1}")
  @CsvSource({"true, false", "false, true", "true, true"})
  void aRoleThatCanTurnTheTriggersOffInItsSessionIsFlagged(boolean superuser, boolean parameter)
      throws SQLException {
    catalog.roles.addFirst(new RoleRow("app_api", superuser, parameter));

    assertThat(verify()).containsExactly(new Finding("none", Item.ROLE));
  }

  /** Os ajustes que mudam o texto do banco são fixados antes de cada consulta, e desfeitos. */
  @Test
  void eachQueryRunsInItsOwnTransactionWithFixedSettings() throws SQLException {
    verify();

    List<String> round =
        List.of(
            "autocommit false",
            "SET LOCAL search_path = pg_catalog, pg_temp",
            "SET LOCAL quote_all_identifiers = off",
            "query",
            "rollback");
    assertThat(catalog.session)
        .containsExactlyElementsOf(
            Stream.generate(() -> round).limit(4).flatMap(List::stream).toList());
  }

  /** O servidor corta as consultas do papel do worker em 30 s: a daqui desiste antes. */
  @Test
  void eachQueryGivesUpBeforeTheServerEndsIt() throws SQLException {
    verify();

    assertThat(catalog.queryTimeouts)
        .hasSize(4)
        .allSatisfy(seconds -> assertThat(seconds).isPositive().isLessThan(30));
  }

  /** Só o catálogo, com o esquema em cada tabela e em cada comparação. */
  @Test
  void theStatementsReadOnlyTheCatalogWithQualifiedNames() throws SQLException {
    verify();

    for (String sql : catalog.statements) {
      Matcher tables = Pattern.compile("\\b(?:FROM|JOIN) (\\S+)").matcher(sql);
      List<String> read = tables.results().map(match -> match.group(1)).toList();
      assertThat(read).isNotEmpty().allMatch(table -> table.startsWith("pg_catalog."));
      assertThat(sql.replace("OPERATOR(pg_catalog.=)", "")).doesNotContain("=");
      assertThat(sql).doesNotContainIgnoringCase("search_path").startsWith("SELECT ");
    }
  }
}
