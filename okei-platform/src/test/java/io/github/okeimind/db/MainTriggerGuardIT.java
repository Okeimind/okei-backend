package io.github.okeimind.db;

import static io.github.okeimind.db.EnvelopeFixtures.update;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.ops.internal.guard.MainTriggerGuard;
import io.github.okeimind.ops.internal.guard.MainTriggerGuard.Finding;
import io.github.okeimind.ops.internal.guard.MainTriggerGuard.Item;
import io.github.okeimind.shared.UuidV7Generator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Ataques aos gatilhos do banco principal, às funções que eles executam, às tabelas por regra e à
 * sessão em réplica. Os dos objetos são feitos pelo administrador sem superusuário, que herda o
 * dono das tabelas, um por teste; os de papel pedem um superusuário para dar o privilégio. Cada um
 * mostra que o banco recusa o dano com a definição da migração e o aceita com o desvio, tudo
 * desfeito, e só então grava o desvio, que a conferência aponta pela conexão do {@code app_worker}.
 * O desvio é desfeito no fim, e a conferência volta a passar.
 */
@Testcontainers
class MainTriggerGuardIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final Instant NOW = Instant.parse("2026-12-24T10:00:00.123456Z");
  private static final String PASSES = "ok";
  private static final String TRIGGER_TIME =
      " INSERT OR UPDATE ON public.control_run FOR EACH ROW"
          + " EXECUTE FUNCTION public.control_run_database_time()";

  /** O que a migração cria, para desfazer o ataque. */
  private static final String CREATE_DATABASE_TIME =
      "CREATE TRIGGER control_run_database_time BEFORE" + TRIGGER_TIME;

  private static final String DROP_DATABASE_TIME =
      "DROP TRIGGER control_run_database_time ON public.control_run";

  private static MigratedPostgres database;
  private static EnvelopeFixtures.Tenant tenant;
  private static UUID envelope;

  /** O dano, que só passa sem a regra. Uma recusa sai como {@link SQLException}. */
  @FunctionalInterface
  private interface Damage {
    void run(Connection connection) throws SQLException;
  }

  @BeforeAll
  static void migrate() throws SQLException {
    database = MigratedPostgres.migrateAsManagedAdministrator(POSTGRES);
    tenant = new EnvelopeFixtures.Tenant(UUID.randomUUID(), UUID.randomUUID(), "production");
    try (Connection admin = database.migrationAdministrator()) {
      admin.setAutoCommit(false);
      TenantFixtures.createOrganization(admin, tenant.organizationId(), "Organização teste", NOW);
      TenantFixtures.createAccount(
          admin, tenant.accountId(), tenant.organizationId(), "production", "Conta teste", NOW);
      envelope = EnvelopeFixtures.envelopeRow(admin, tenant, NOW);
      EnvelopeFixtures.envelopeTrail(admin, tenant, envelope, "envelope.created");
      update(
          admin,
          "INSERT INTO public.audit_checkpoint (environment, id, created_at, leaf_count,"
              + " merkle_root, checkpoint_hash, tsa_token, tsa_gen_time, worm_key,"
              + " worm_version_id) VALUES ('production', 1, now(), 0, ?, ?, '\\x00', now(),"
              + " 'test', 'test')",
          EnvelopeFixtures.hex(EnvelopeFixtures.randomBytes(32)),
          EnvelopeFixtures.hex(EnvelopeFixtures.randomBytes(32)));
      update(
          admin,
          "INSERT INTO public.control_run (control, environment)"
              + " VALUES ('anchor_conference', 'production')");
      admin.commit();
    }
  }

  private static List<Finding> verify() throws SQLException {
    PGSimpleDataSource worker = new PGSimpleDataSource();
    worker.setUrl(POSTGRES.getJdbcUrl());
    worker.setUser("app_worker");
    worker.setPassword(database.passwordOf("app_worker"));
    return new MainTriggerGuard(worker, new SimpleMeterRegistry()).verify();
  }

  private static void execute(Connection connection, List<String> statements) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      for (String sql : statements) {
        statement.execute(sql);
      }
    }
  }

  private static void commit(List<String> statements) throws SQLException {
    try (Connection admin = database.migrationAdministrator()) {
      admin.setAutoCommit(false);
      execute(admin, statements);
      admin.commit();
    }
  }

  /** SQLSTATE do dano depois dos comandos, tudo desfeito. */
  private static String damageAfter(List<String> statements, Damage damage) throws SQLException {
    try (Connection admin = database.migrationAdministrator()) {
      admin.setAutoCommit(false);
      execute(admin, statements);
      try {
        damage.run(admin);
        return PASSES;
      } catch (SQLException e) {
        return e.getSQLState();
      } finally {
        admin.rollback();
      }
    }
  }

  private static void attack(
      List<String> apply, List<String> undo, Damage damage, String refusal, Finding... expected)
      throws SQLException {
    assertThat(damageAfter(List.of(), damage)).as("com a definição da migração").isEqualTo(refusal);
    assertThat(damageAfter(apply, damage)).as("o ataque funciona").isEqualTo(PASSES);
    flagged(apply, undo, expected);
  }

  private static void flagged(List<String> apply, List<String> undo, Finding... expected)
      throws SQLException {
    assertThat(verify()).as("antes do desvio").isEmpty();
    try {
      commit(apply);
      assertThat(verify()).containsExactly(expected);
    } finally {
      commit(undo);
    }
    assertThat(verify()).as("desfeito o desvio").isEmpty();
  }

  /** O comando que recria a função como a migração a deixou, lido antes do ataque. */
  private static String definitionOf(String function) throws SQLException {
    try (Connection admin = database.migrationAdministrator()) {
      return EnvelopeFixtures.strings(
              admin,
              "SELECT pg_get_functiondef(p.oid) FROM pg_proc p"
                  + " WHERE p.pronamespace = 'public'::regnamespace AND p.proname = ?",
              function)
          .getFirst();
    }
  }

  // Danos

  private static final Damage CONCLUSION_IN_THE_FUTURE =
      connection ->
          update(
              connection,
              "INSERT INTO public.control_run (control, environment, concluded_at)"
                  + " VALUES ('destruction_verifier', 'all', now() + interval '30 days')");

  /** Uma linha de outbox com o tipo de um evento que a trilha não tem. */
  private static final Damage OUTBOX_WITHOUT_TRAIL =
      connection -> {
        UUID event = new UuidV7Generator(Clock.fixed(NOW, ZoneOffset.UTC)).next();
        update(
            connection,
            "INSERT INTO public.outbox_event (event_id, organization_id, account_id, environment,"
                + " envelope_id, sequence, type, payload, created_at)"
                + " VALUES (?, ?, ?, 'production', ?, 1, 'envelope.completed', ?::jsonb, now())",
            event,
            tenant.organizationId(),
            tenant.accountId(),
            envelope,
            EnvelopeFixtures.outboxPayload(
                event, "envelope.completed", envelope, tenant.accountId()));
      };

  // Controle

  @Test
  void theMigratedDatabasePassesWithoutFinding() throws SQLException {
    assertThat(verify()).isEmpty();
  }

  // Gatilho desligado

  @ParameterizedTest
  @ValueSource(strings = {"DISABLE", "ENABLE REPLICA"})
  void aTriggerThatDoesNotFireLetsAConclusionInTheFutureInAndIsFlagged(String state)
      throws SQLException {
    attack(
        List.of("ALTER TABLE public.control_run " + state + " TRIGGER control_run_database_time"),
        List.of("ALTER TABLE public.control_run ENABLE TRIGGER control_run_database_time"),
        CONCLUSION_IN_THE_FUTURE,
        "CR001",
        new Finding("control_run", Item.TRIGGER));
  }

  // Gatilho trocado

  @Test
  void theSameNameOverAnotherFunctionIsFlagged() throws SQLException {
    attack(
        List.of(
            "CREATE FUNCTION public.accepts_any_instant() RETURNS trigger LANGUAGE plpgsql"
                + " AS $$ BEGIN RETURN NEW; END; $$",
            DROP_DATABASE_TIME,
            "CREATE TRIGGER control_run_database_time BEFORE INSERT OR UPDATE"
                + " ON public.control_run FOR EACH ROW"
                + " EXECUTE FUNCTION public.accepts_any_instant()"),
        List.of(
            DROP_DATABASE_TIME, "DROP FUNCTION public.accepts_any_instant()", CREATE_DATABASE_TIME),
        CONCLUSION_IN_THE_FUTURE,
        "CR001",
        new Finding("control_run", Item.TRIGGER));
  }

  /** Depois da linha gravada, a hora posta pela função se perde: a conclusão fica com a antiga. */
  @Test
  void anotherTimingLeavesTheOldInstantAndIsFlagged() throws SQLException {
    attack(
        List.of(
            DROP_DATABASE_TIME, "CREATE TRIGGER control_run_database_time AFTER" + TRIGGER_TIME),
        List.of(DROP_DATABASE_TIME, CREATE_DATABASE_TIME),
        connection -> {
          String instant =
              "SELECT concluded_at::text FROM public.control_run"
                  + " WHERE control = 'anchor_conference'";
          String before = EnvelopeFixtures.strings(connection, instant).getFirst();
          update(
              connection,
              "UPDATE public.control_run SET conclusions = conclusions + 1"
                  + " WHERE control = 'anchor_conference'");
          if (!EnvelopeFixtures.strings(connection, instant).getFirst().equals(before)) {
            throw new SQLException("the instant followed the database clock", "MOVED");
          }
        },
        "MOVED",
        new Finding("control_run", Item.TRIGGER));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "CREATE TRIGGER control_run_database_time BEFORE INSERT ON public.control_run"
            + " FOR EACH ROW EXECUTE FUNCTION public.control_run_database_time()",
        "CREATE TRIGGER control_run_database_time BEFORE INSERT OR UPDATE ON public.control_run"
            + " FOR EACH ROW WHEN (NEW.concluded_at IS NULL)"
            + " EXECUTE FUNCTION public.control_run_database_time()",
        "CREATE TRIGGER control_run_database_time BEFORE INSERT OR UPDATE OF conclusions"
            + " ON public.control_run"
            + " FOR EACH ROW EXECUTE FUNCTION public.control_run_database_time()"
      })
  void aTriggerThatSkipsSomeUpdatesIsFlagged(String narrower) throws SQLException {
    attack(
        List.of(DROP_DATABASE_TIME, narrower),
        List.of(DROP_DATABASE_TIME, CREATE_DATABASE_TIME),
        connection ->
            update(
                connection,
                "UPDATE public.control_run SET concluded_at = now() + interval '30 days'"
                    + " WHERE control = 'anchor_conference'"),
        "CR001",
        new Finding("control_run", Item.TRIGGER));
  }

  /** O gatilho a mais roda depois, pela ordem do nome, e troca a hora que o primeiro pôs. */
  @Test
  void anExtraTriggerOnATableOfTheListIsFlagged() throws SQLException {
    attack(
        List.of(
            "CREATE FUNCTION public.moves_the_instant() RETURNS trigger LANGUAGE plpgsql AS $$"
                + " BEGIN NEW.concluded_at := now() + interval '30 days'; RETURN NEW; END; $$",
            "CREATE TRIGGER moves_the_instant BEFORE INSERT ON public.control_run"
                + " FOR EACH ROW EXECUTE FUNCTION public.moves_the_instant()"),
        List.of(
            "DROP TRIGGER moves_the_instant ON public.control_run",
            "DROP FUNCTION public.moves_the_instant()"),
        connection -> {
          update(
              connection,
              "INSERT INTO public.control_run (control, environment)"
                  + " VALUES ('destruction_verifier', 'all')");
          if (EnvelopeFixtures.strings(
                  connection,
                  "SELECT 'future' FROM public.control_run WHERE control = 'destruction_verifier'"
                      + " AND concluded_at > now() + interval '29 days'")
              .isEmpty()) {
            throw new SQLException("the instant is the one of the database clock", "CLOCK");
          }
        },
        "CLOCK",
        new Finding("control_run", Item.TRIGGER));
  }

  // Gatilho removido

  @Test
  void theDroppedOutboxTriggerLetsAnEventWithoutTrailInAndIsFlagged() throws SQLException {
    attack(
        List.of("DROP TRIGGER outbox_event_has_trail ON public.outbox_event"),
        List.of(
            "CREATE TRIGGER outbox_event_has_trail AFTER INSERT ON public.outbox_event"
                + " FOR EACH ROW EXECUTE FUNCTION public.outbox_event_has_trail()"),
        OUTBOX_WITHOUT_TRAIL,
        "OB001",
        new Finding("outbox_event", Item.TRIGGER));
  }

  @Test
  void theDroppedTrailTriggerLetsAnEventChangeAndIsFlagged() throws SQLException {
    attack(
        List.of("DROP TRIGGER audit_event_immutable ON public.audit_event"),
        List.of(
            "CREATE TRIGGER audit_event_immutable BEFORE UPDATE OR DELETE ON public.audit_event"
                + " FOR EACH ROW EXECUTE FUNCTION public.audit_event_immutable()"),
        connection ->
            assertThat(
                    update(
                        connection,
                        "UPDATE public.audit_event SET payload = '{\"changed\": true}'"
                            + " WHERE scope_id = ?",
                        envelope))
                .isEqualTo(1),
        "AT001",
        new Finding("audit_event", Item.TRIGGER));
  }

  /** O gatilho adiado: o evento entra sem a cabeça avançar, e o {@code COMMIT} não reclama. */
  @Test
  void theDroppedHeadTriggerLetsAnUncoveredEventInAndIsFlagged() throws SQLException {
    attack(
        List.of("DROP TRIGGER audit_event_head_covers ON public.audit_event"),
        List.of(
            "CREATE CONSTRAINT TRIGGER audit_event_head_covers AFTER INSERT ON public.audit_event"
                + " DEFERRABLE INITIALLY DEFERRED"
                + " FOR EACH ROW EXECUTE FUNCTION public.audit_event_head_covers()"),
        connection -> {
          update(
              connection,
              "INSERT INTO public.audit_chain (environment, scope_type, scope_id,"
                  + " organization_id, account_id) VALUES ('production', 'account', ?, ?, ?)",
              tenant.accountId(),
              tenant.organizationId(),
              tenant.accountId());
          update(
              connection,
              "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
                  + " organization_id, account_id, hash, event_type, occurred_at, actor_type,"
                  + " actor_id, payload) VALUES ('production', 'account', ?, 1, ?, ?, ?,"
                  + " 'account.updated', now(), 'platform', 'test', '{}'::jsonb)",
              tenant.accountId(),
              tenant.organizationId(),
              tenant.accountId(),
              EnvelopeFixtures.hex(EnvelopeFixtures.randomBytes(32)));
          execute(connection, List.of("SET CONSTRAINTS ALL IMMEDIATE"));
        },
        "AT004",
        new Finding("audit_event", Item.TRIGGER));
  }

  @Test
  void theDroppedCheckpointTriggerLetsACheckpointChangeAndIsFlagged() throws SQLException {
    attack(
        List.of("DROP TRIGGER audit_checkpoint_immutable ON public.audit_checkpoint"),
        List.of(
            "CREATE TRIGGER audit_checkpoint_immutable BEFORE UPDATE OR DELETE"
                + " ON public.audit_checkpoint"
                + " FOR EACH ROW EXECUTE FUNCTION public.audit_checkpoint_immutable()"),
        connection ->
            assertThat(
                    update(
                        connection,
                        "UPDATE public.audit_checkpoint SET merkle_root = ? WHERE id = 1",
                        EnvelopeFixtures.hex(EnvelopeFixtures.randomBytes(32))))
                .isEqualTo(1),
        "AT005",
        new Finding("audit_checkpoint", Item.TRIGGER));
  }

  // Função alterada

  /** Mesma assinatura, mesmo dono, mesmos ajustes e grants: só o corpo muda. */
  private static String replaced(String function, String result) {
    return "CREATE OR REPLACE FUNCTION public."
        + function
        + "() RETURNS trigger LANGUAGE plpgsql SECURITY INVOKER"
        + " SET search_path = pg_catalog, pg_temp AS $$ BEGIN RETURN "
        + result
        + "; END; $$";
  }

  @Test
  void theReplacedBodyOfTheDatabaseTimeIsFlagged() throws SQLException {
    attack(
        List.of(replaced("control_run_database_time", "NEW")),
        List.of(definitionOf("control_run_database_time")),
        CONCLUSION_IN_THE_FUTURE,
        "CR001",
        new Finding("control_run", Item.TRIGGER_FUNCTION));
  }

  @Test
  void theReplacedBodyOfTheOutboxTriggerIsFlagged() throws SQLException {
    attack(
        List.of(replaced("outbox_event_has_trail", "NULL")),
        List.of(definitionOf("outbox_event_has_trail")),
        OUTBOX_WITHOUT_TRAIL,
        "OB001",
        new Finding("outbox_event", Item.TRIGGER_FUNCTION));
  }

  /**
   * Com {@code public} antes do catálogo, o {@code =} de texto da função passa a ser o que quem
   * ataca criou, e todo evento tem trilha. O corpo da função não muda.
   */
  @Test
  void theSearchPathWithAShadowOperatorIsFlagged() throws SQLException {
    attack(
        List.of(
            "CREATE FUNCTION public.always_equal(text, text) RETURNS boolean LANGUAGE sql"
                + " IMMUTABLE AS 'SELECT true'",
            "CREATE OPERATOR public.= (LEFTARG = text, RIGHTARG = text,"
                + " FUNCTION = public.always_equal)",
            "ALTER FUNCTION public.outbox_event_has_trail()"
                + " SET search_path = public, pg_catalog, pg_temp"),
        List.of(
            "ALTER FUNCTION public.outbox_event_has_trail()"
                + " SET search_path = pg_catalog, pg_temp",
            "DROP OPERATOR public.= (text, text)",
            "DROP FUNCTION public.always_equal(text, text)"),
        OUTBOX_WITHOUT_TRAIL,
        "OB001",
        new Finding("outbox_event", Item.TRIGGER_FUNCTION));
  }

  /**
   * O dono e o {@code SECURITY} trocados não deixam nada entrar sozinhos: o corpo ainda é o da
   * migração. Preparam o passo seguinte, a troca do corpo por outro papel ou a execução com o
   * privilégio do dono, e por isso são desvio sem dano a mostrar.
   */
  static Stream<Arguments> attributes() {
    return Stream.of(
        Arguments.of("SECURITY DEFINER", "SECURITY INVOKER"),
        Arguments.of("OWNER TO CURRENT_USER", "OWNER TO app_migrator"),
        Arguments.of("SET row_security = off", "RESET row_security"),
        Arguments.of("RESET search_path", "SET search_path = pg_catalog, pg_temp"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("attributes")
  void aChangedAttributeOfTheFunctionIsFlagged(String change, String undo) throws SQLException {
    String alter = "ALTER FUNCTION public.control_run_database_time() ";
    flagged(
        List.of(alter + change),
        List.of(alter + undo),
        new Finding("control_run", Item.TRIGGER_FUNCTION));
  }

  /**
   * Os dois ajustes mudam o texto que o banco devolve, e gravados no banco valem para toda sessão
   * nova. A conferência fixa os dela: sem desvio, não acusa; com um, acusa só ele.
   */
  @Test
  void theSettingsThatChangeTheTextOfADefinitionDoNotRaiseAFalseFinding() throws SQLException {
    String change = "ALTER DATABASE " + POSTGRES.getDatabaseName();
    String disable = "ALTER TABLE public.file DISABLE TRIGGER file_guard";
    try {
      superuser(
          List.of(
              "CREATE DOMAIN public.text AS pg_catalog.text",
              change + " SET quote_all_identifiers = on",
              change + " SET search_path = public, pg_catalog"));
      try (Connection worker = database.connectAs("app_worker")) {
        assertThat(
                EnvelopeFixtures.strings(
                    worker,
                    "SELECT pg_get_functiondef("
                        + "'public.status_transition_allowed(pg_catalog.text, pg_catalog.text,"
                        + " pg_catalog.text)'::regprocedure)"))
            .singleElement()
            .asString()
            .contains(
                "\"public\".\"status_transition_allowed\"(\"p_machine\" \"pg_catalog\".\"text\"");
      }
      assertThat(verify()).isEmpty();

      commit(List.of(disable));
      assertThat(verify()).containsExactly(new Finding("file", Item.TRIGGER));
    } finally {
      commit(List.of(disable.replace("DISABLE", "ENABLE")));
      superuser(
          List.of(
              change + " RESET quote_all_identifiers",
              change + " RESET search_path",
              "DROP DOMAIN public.text"));
    }
    assertThat(verify()).as("desfeitos os ajustes").isEmpty();
  }

  // Função chamada pelas dos gatilhos

  private static final Finding[] CALLERS_OF_THE_TRANSITIONS =
      Stream.of("document", "envelope", "signer", "signing_link")
          .map(table -> new Finding(table, Item.TRIGGER_FUNCTION))
          .toArray(Finding[]::new);

  /** Um documento pendente dado como concluído, sem passar pelo selo. */
  private static final Damage DOCUMENT_COMPLETED_WITHOUT_THE_SEAL =
      connection -> {
        UUID created = EnvelopeFixtures.envelopeWithDocument(connection, tenant, NOW);
        assertThat(
                update(
                    connection,
                    "UPDATE public.document SET status = 'completed' WHERE envelope_id = ?",
                    created))
            .isEqualTo(1);
      };

  private static final String TRANSITIONS = "public.status_transition_allowed";

  @Test
  void theReplacedBodyOfTheTransitionsLetsADocumentSkipTheSealAndIsFlagged() throws SQLException {
    attack(
        List.of(
            "CREATE OR REPLACE FUNCTION "
                + TRANSITIONS
                + "(p_machine text, p_from text, p_to text) RETURNS boolean LANGUAGE sql"
                + " IMMUTABLE SET search_path = pg_catalog, pg_temp AS $$ SELECT true $$"),
        List.of(definitionOf("status_transition_allowed")),
        DOCUMENT_COMPLETED_WITHOUT_THE_SEAL,
        "EN001",
        CALLERS_OF_THE_TRANSITIONS);
  }

  private static final String DROP_TRANSITIONS =
      "DROP FUNCTION " + TRANSITIONS + "(text, text, text)";

  /** A definição dada, com o dono e os grants da migração. */
  private static List<String> transitionsAs(String definition) {
    return List.of(
        definition,
        "ALTER FUNCTION " + TRANSITIONS + "(text, text, text) OWNER TO app_migrator",
        "GRANT EXECUTE ON FUNCTION "
            + TRANSITIONS
            + "(text, text, text) TO app_api, app_worker, app_seal");
  }

  private static List<String> recreated(String definition) {
    return Stream.concat(Stream.of(DROP_TRANSITIONS), transitionsAs(definition).stream()).toList();
  }

  /** O banco deixa apagar: ele não sabe que os corpos a chamam. */
  @Test
  void theDroppedFunctionOfTheTransitionsIsFlagged() throws SQLException {
    flagged(
        List.of(DROP_TRANSITIONS),
        transitionsAs(definitionOf("status_transition_allowed")),
        CALLERS_OF_THE_TRANSITIONS);
  }

  /** O que a conferência via antes de ler a definição inteira. */
  private static String bodyAndAttributes(Connection connection) throws SQLException {
    return EnvelopeFixtures.strings(
            connection,
            "SELECT concat_ws('|', oidvectortypes(proargtypes), md5(prosrc), prosecdef,"
                + " proconfig, pg_get_userbyid(proowner)) FROM pg_proc"
                + " WHERE oid = 'public.status_transition_allowed(text, text, text)'::regprocedure")
        .getFirst();
  }

  /**
   * Com os nomes de {@code p_from} e {@code p_to} trocados, o corpo é o mesmo e as transições valem
   * ao contrário: o documento selado volta a selar. O dono, o {@code SECURITY}, os ajustes e os
   * tipos também não mudam, e só a definição inteira mostra a troca.
   */
  @Test
  void theSwappedNamesOfTheParametersInvertTheTransitionsAndAreFlagged() throws SQLException {
    String original = definitionOf("status_transition_allowed");
    String swapped = original.replace("p_from text, p_to text", "p_to text, p_from text");
    assertThat(swapped).isNotEqualTo(original);
    try (Connection admin = database.migrationAdministrator()) {
      admin.setAutoCommit(false);
      String before = bodyAndAttributes(admin);
      execute(admin, recreated(swapped));
      assertThat(bodyAndAttributes(admin)).isEqualTo(before);
      admin.rollback();
    }

    attack(
        recreated(swapped),
        recreated(original),
        connection -> {
          if (!EnvelopeFixtures.strings(
                  connection,
                  "SELECT status_transition_allowed('document', 'completed', 'sealing')::text")
              .contains("true")) {
            throw new SQLException("the sealed document stays sealed", "SEALED");
          }
        },
        "SEALED",
        CALLERS_OF_THE_TRANSITIONS);
  }

  /** Cada parte da definição que a troca do corpo não alcança, mudada sozinha. */
  @ParameterizedTest(name = "{0}: {1}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          p_to text)      | p_to text DEFAULT 'completed')
          RETURNS boolean | RETURNS SETOF boolean
          IMMUTABLE       | STABLE
          IMMUTABLE       | IMMUTABLE STRICT
          IMMUTABLE       | IMMUTABLE PARALLEL SAFE
          IMMUTABLE       | IMMUTABLE COST 1
          """)
  void aChangedPartOfTheDefinitionOfTheTransitionsIsFlagged(String part, String changed)
      throws SQLException {
    String original = definitionOf("status_transition_allowed");
    assertThat(original).containsOnlyOnce(part);

    flagged(
        recreated(original.replace(part, changed)),
        recreated(original),
        CALLERS_OF_THE_TRANSITIONS);
  }

  /** A de agregação não tem definição a mostrar, e a conferência não pode parar por isso. */
  @Test
  void anAggregateWithTheNameOfAListedFunctionIsFlagged() throws SQLException {
    flagged(
        List.of(
            "CREATE AGGREGATE public.file_guard(boolean) (SFUNC = booland_statefunc,"
                + " STYPE = boolean)"),
        List.of("DROP AGGREGATE public.file_guard(boolean)"),
        new Finding("file", Item.TRIGGER_FUNCTION));
  }

  @Test
  void aSecondFunctionWithTheNameOfTheTransitionsIsFlagged() throws SQLException {
    flagged(
        List.of(
            "CREATE FUNCTION "
                + TRANSITIONS
                + "(text, varchar, text) RETURNS boolean LANGUAGE sql AS 'SELECT true'"),
        List.of("DROP FUNCTION " + TRANSITIONS + "(text, varchar, text)"),
        CALLERS_OF_THE_TRANSITIONS);
  }

  // Regras

  /** A regra troca o comando antes de o gatilho existir para ele: a conclusão some sem erro. */
  @Test
  void aRuleInsteadOfTheInsertLosesTheConclusionAndIsFlagged() throws SQLException {
    attack(
        List.of("CREATE RULE loses AS ON INSERT TO public.control_run DO INSTEAD NOTHING"),
        List.of("DROP RULE loses ON public.control_run"),
        connection -> {
          update(
              connection,
              "INSERT INTO public.control_run (control, environment)"
                  + " VALUES ('destruction_verifier', 'all')");
          requireNone(
              connection,
              "SELECT 'kept' FROM public.control_run WHERE control = 'destruction_verifier'");
        },
        "KEPT",
        new Finding("control_run", Item.RULE));
  }

  /** O evento entra como antes, com a trilha conferida, e uma cópia sai para fora da RLS. */
  @Test
  void aRuleThatAlsoCopiesTheRowIsFlagged() throws SQLException {
    attack(
        List.of(
            "CREATE TABLE public.copied (payload jsonb)",
            "ALTER TABLE public.copied OWNER TO app_migrator",
            "CREATE RULE copies AS ON INSERT TO public.outbox_event"
                + " DO ALSO INSERT INTO public.copied VALUES (NEW.payload)"),
        List.of("DROP RULE copies ON public.outbox_event", "DROP TABLE public.copied"),
        connection -> {
          UUID event = new UuidV7Generator(Clock.fixed(NOW, ZoneOffset.UTC)).next();
          update(
              connection,
              "INSERT INTO public.outbox_event (event_id, organization_id, account_id,"
                  + " environment, envelope_id, sequence, type, payload, created_at)"
                  + " VALUES (?, ?, ?, 'production', ?, 1, 'envelope.created', ?::jsonb, now())",
              event,
              tenant.organizationId(),
              tenant.accountId(),
              envelope,
              EnvelopeFixtures.outboxPayload(
                  event, "envelope.created", envelope, tenant.accountId()));
          assertThat(
                  EnvelopeFixtures.strings(
                      connection, "SELECT payload ->> 'event_id' FROM public.copied"))
              .containsExactly(event.toString());
        },
        // Sem a regra não há a tabela da cópia
        "42P01",
        new Finding("outbox_event", Item.RULE));
  }

  /** A tabela não tem gatilho na lista, e o rótulo não traz o nome dela. */
  @Test
  void aRuleOnATableOutsideTheListIsFlagged() throws SQLException {
    UUID organization = UUID.randomUUID();
    attack(
        List.of("CREATE RULE loses AS ON INSERT TO public.organization DO INSTEAD NOTHING"),
        List.of("DROP RULE loses ON public.organization"),
        connection -> {
          TenantFixtures.createOrganization(connection, organization, "Organização teste", NOW);
          requireNone(
              connection, "SELECT 'kept' FROM public.organization WHERE id = ?", organization);
        },
        "KEPT",
        new Finding("other", Item.RULE));
  }

  private static void requireNone(Connection connection, String sql, Object... parameters)
      throws SQLException {
    if (!EnvelopeFixtures.strings(connection, sql, parameters).isEmpty()) {
      throw new SQLException("the row is in the table", "KEPT");
    }
  }

  // Sessão em réplica

  private static final String SET_REPLICA = "SET LOCAL session_replication_role = replica";
  private static final Finding REPLICA_ROLE = new Finding("none", Item.ROLE);

  /** O que o {@code app_worker} pode pedir e só o gatilho recusa. */
  private static final Damage CONCLUSIONS_FROM_NOWHERE =
      connection ->
          assertThat(
                  update(
                      connection,
                      "UPDATE public.control_run SET conclusions = conclusions + 100"
                          + " WHERE control = 'anchor_conference'"))
              .isEqualTo(1);

  /** SQLSTATE do dano na conexão dada, depois dos comandos, tudo desfeito. */
  private static String damageIn(Connection opened, List<String> statements, Damage damage)
      throws SQLException {
    try (opened) {
      opened.setAutoCommit(false);
      try {
        execute(opened, statements);
        damage.run(opened);
        return PASSES;
      } catch (SQLException e) {
        return e.getSQLState();
      } finally {
        opened.rollback();
      }
    }
  }

  private static void superuser(List<String> statements) throws SQLException {
    try (Connection superuser = database.admin()) {
      execute(superuser, statements);
    }
  }

  private static void roleFlagged(List<String> grant, List<String> undo, Attempt attempt)
      throws SQLException {
    assertThat(attempt.run()).as("sem o privilégio").isNotEqualTo(PASSES);
    assertThat(verify()).as("antes do desvio").isEmpty();
    try {
      superuser(grant);
      assertThat(attempt.run()).as("com o privilégio").isEqualTo(PASSES);
      assertThat(verify()).containsExactly(REPLICA_ROLE);
    } finally {
      superuser(undo);
    }
    assertThat(verify()).as("desfeito o desvio").isEmpty();
  }

  /** O dano pela sessão em réplica, com o SQLSTATE dele. */
  @FunctionalInterface
  private interface Attempt {
    String run() throws SQLException;
  }

  /** Sem superusuário e sem o privilégio, ninguém que conecta põe a própria sessão em réplica. */
  @Test
  void neitherTheRolesOfTheApplicationNorTheAdministratorCanSetTheSessionToReplica()
      throws SQLException {
    List<String> roles;
    try (Connection admin = database.admin()) {
      roles =
          EnvelopeFixtures.strings(
              admin,
              "SELECT rolname FROM pg_roles WHERE rolcanlogin AND starts_with(rolname, 'app_')"
                  + " ORDER BY rolname");
    }
    assertThat(roles)
        .containsExactly(
            "app_api", "app_migrator", "app_ops", "app_seal", "app_validator", "app_worker");
    for (String role : roles) {
      try (Connection connection = database.connectAs(role)) {
        assertThat(
                EnvelopeFixtures.sqlState(
                    () -> execute(connection, List.of("SET session_replication_role = replica"))))
            .as(role)
            .isEqualTo("42501");
      }
    }
    try (Connection administrator = database.migrationAdministrator()) {
      assertThat(
              EnvelopeFixtures.sqlState(
                  () -> execute(administrator, List.of("SET session_replication_role = replica"))))
          .isEqualTo("42501");
    }
  }

  /** Quem recebe o privilégio, por qual caminho, e os comandos que o {@code app_worker} dá. */
  static Stream<Arguments> waysToTheParameter() {
    String set = "GRANT SET ON PARAMETER session_replication_role TO ";
    String revoke = "REVOKE SET ON PARAMETER session_replication_role FROM ";
    String holder = "CREATE ROLE replica_holder NOLOGIN";
    String drop = "DROP ROLE replica_holder";
    return Stream.of(
        Arguments.of(
            "direto",
            List.of(set + "app_worker"),
            List.of(revoke + "app_worker"),
            List.of(SET_REPLICA)),
        Arguments.of(
            "a todos", List.of(set + "PUBLIC"), List.of(revoke + "PUBLIC"), List.of(SET_REPLICA)),
        Arguments.of(
            "herdado por filiação",
            List.of(holder, set + "replica_holder", "GRANT replica_holder TO app_worker"),
            List.of(revoke + "replica_holder", drop),
            List.of(SET_REPLICA)),
        Arguments.of(
            "herdado a dois saltos",
            List.of(
                holder,
                "CREATE ROLE replica_group NOLOGIN",
                set + "replica_holder",
                "GRANT replica_holder TO replica_group",
                "GRANT replica_group TO app_worker"),
            List.of(revoke + "replica_holder", drop, "DROP ROLE replica_group"),
            List.of(SET_REPLICA)),
        Arguments.of(
            "por filiação sem herança, com SET ROLE",
            List.of(
                holder,
                set + "replica_holder",
                "GRANT replica_holder TO app_worker WITH INHERIT FALSE, SET TRUE"),
            List.of(revoke + "replica_holder", drop),
            List.of("SET LOCAL ROLE replica_holder", SET_REPLICA, "RESET ROLE")),
        Arguments.of(
            "superusuário",
            List.of("ALTER ROLE app_worker SUPERUSER"),
            List.of("ALTER ROLE app_worker NOSUPERUSER"),
            List.of(SET_REPLICA)),
        Arguments.of(
            "membro de um superusuário",
            List.of(holder + " SUPERUSER", "GRANT replica_holder TO app_worker"),
            List.of(drop),
            List.of("SET LOCAL ROLE replica_holder", SET_REPLICA, "RESET ROLE")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("waysToTheParameter")
  void aRoleOfTheApplicationThatCanSetTheSessionToReplicaIsFlagged(
      String name, List<String> grant, List<String> undo, List<String> session)
      throws SQLException {
    assertThat(damageIn(database.connectAs("app_worker"), List.of(), CONCLUSIONS_FROM_NOWHERE))
        .as("na sessão comum, o gatilho recusa")
        .isEqualTo("CR002");

    roleFlagged(
        grant,
        undo,
        () -> damageIn(database.connectAs("app_worker"), session, CONCLUSIONS_FROM_NOWHERE));
  }

  @Test
  void theAdministratorThatCanSetTheSessionToReplicaIsFlagged() throws SQLException {
    String administrator = database.migrationUser();

    roleFlagged(
        List.of("GRANT SET ON PARAMETER session_replication_role TO " + administrator),
        List.of("REVOKE SET ON PARAMETER session_replication_role FROM " + administrator),
        () ->
            damageIn(
                database.migrationAdministrator(), List.of(SET_REPLICA), CONCLUSION_IN_THE_FUTURE));
  }

  /** Outro papel com a posse das tabelas também migra, mesmo sem ser o dono do banco. */
  @Test
  void aSecondOwnerOfTheTablesThatIsASuperuserIsFlagged() throws SQLException {
    assertThat(verify()).as("antes do desvio").isEmpty();
    try {
      superuser(
          List.of("CREATE ROLE second_admin SUPERUSER", "GRANT app_migrator TO second_admin"));
      assertThat(verify()).containsExactly(REPLICA_ROLE);
    } finally {
      superuser(List.of("DROP ROLE second_admin"));
    }
    assertThat(verify()).as("desfeito o desvio").isEmpty();
  }

  /** O dono do banco é conferido por ser o dono: aqui ele não migra e não está em lista nenhuma. */
  @Test
  void theOwnerOfTheDatabaseThatIsNotAMemberOfTheOwnerOfTheTablesIsFlagged() throws SQLException {
    String owner = "ALTER DATABASE " + POSTGRES.getDatabaseName() + " OWNER TO ";
    try {
      superuser(
          List.of(
              "CREATE ROLE database_owner NOLOGIN",
              "GRANT SET ON PARAMETER session_replication_role TO database_owner"));
      assertThat(
              asSuperuser("SELECT pg_has_role('database_owner', 'app_migrator', 'MEMBER')::text"))
          .containsExactly("false");
      assertThat(verify()).as("com o privilégio, antes de ser dono").isEmpty();

      superuser(List.of(owner + "database_owner"));
      assertThat(verify()).containsExactly(REPLICA_ROLE);
    } finally {
      superuser(
          List.of(
              owner + database.migrationUser(),
              "REVOKE SET ON PARAMETER session_replication_role FROM database_owner",
              "DROP ROLE database_owner"));
    }
    assertThat(verify()).as("desfeito o desvio").isEmpty();
  }

  private static List<String> asSuperuser(String sql) throws SQLException {
    try (Connection superuser = database.admin()) {
      return EnvelopeFixtures.strings(superuser, sql);
    }
  }

  private static final List<String> PRIVILEGE_WITHOUT_INHERITANCE =
      List.of(
          "CREATE ROLE replica_holder NOLOGIN",
          "GRANT SET ON PARAMETER session_replication_role TO replica_holder",
          "GRANT replica_holder TO app_worker WITH INHERIT FALSE, SET TRUE");
  private static final List<String> WITHOUT_THE_HOLDER =
      List.of(
          "REVOKE SET ON PARAMETER session_replication_role FROM replica_holder",
          "DROP ROLE replica_holder");

  /** O dano deste caminho está nos casos acima; aqui, o que o banco responde sobre o membro. */
  @Test
  void theMemberForWhichTheDatabaseAnswersNoIsFlaggedThroughTheRoleItCanTake() throws SQLException {
    try {
      superuser(PRIVILEGE_WITHOUT_INHERITANCE);
      assertThat(
              asSuperuser(
                  "SELECT has_parameter_privilege('app_worker', 'session_replication_role',"
                      + " 'SET')::text"))
          .containsExactly("false");
      assertThat(verify()).containsExactly(REPLICA_ROLE);
    } finally {
      superuser(WITHOUT_THE_HOLDER);
    }
  }

  /** A consulta que o guia dá ao administrador para achar o papel, com o texto lido do guia. */
  private static List<String> rolesFoundByTheGuide() throws SQLException, IOException {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    String guide =
        Files.readString(
            module.toAbsolutePath().getParent().resolve("docs/dev/gatilhos-do-banco.md"));
    Matcher blocks = Pattern.compile("```sql\n(.*?);\n```", Pattern.DOTALL).matcher(guide);
    List<String> queries =
        blocks
            .results()
            .map(block -> block.group(1))
            .filter(sql -> sql.contains("has_parameter_privilege"))
            .toList();
    assertThat(queries).hasSize(1);
    try (Connection administrator = database.migrationAdministrator()) {
      return EnvelopeFixtures.strings(
          administrator,
          "SELECT concat_ws(' ', papel, vem_de, superusuario, set, alter_system) FROM ("
              + queries.getFirst()
              + ") found");
    }
  }

  @Test
  void theQueryOfTheGuideNamesTheRoleAndWhereThePrivilegeComesFrom() throws Exception {
    assertThat(rolesFoundByTheGuide()).as("sem desvio").isEmpty();
    try {
      superuser(PRIVILEGE_WITHOUT_INHERITANCE);
      assertThat(verify()).containsExactly(REPLICA_ROLE);
      // Quem migra é membro do app_worker e chega ao privilégio por ele
      assertThat(rolesFoundByTheGuide())
          .containsExactly(
              "app_worker replica_holder f t f",
              database.migrationUser() + " replica_holder f t f");
    } finally {
      superuser(WITHOUT_THE_HOLDER);
    }
    try {
      superuser(List.of("ALTER ROLE app_api SUPERUSER"));
      assertThat(rolesFoundByTheGuide()).contains("app_api app_api t t t");
    } finally {
      superuser(List.of("ALTER ROLE app_api NOSUPERUSER"));
    }
    assertThat(rolesFoundByTheGuide()).as("desfeito o desvio").isEmpty();
  }

  /** {@code ALTER SYSTEM} não vale na sessão, mas muda o padrão de todas. */
  @Test
  void theRightToChangeTheDefaultOfTheParameterIsFlagged() throws SQLException {
    assertThat(verify()).as("antes do desvio").isEmpty();
    try {
      superuser(List.of("GRANT ALTER SYSTEM ON PARAMETER session_replication_role TO app_worker"));
      assertThat(verify()).containsExactly(REPLICA_ROLE);
    } finally {
      superuser(
          List.of("REVOKE ALTER SYSTEM ON PARAMETER session_replication_role FROM app_worker"));
    }
    assertThat(verify()).as("desfeito o desvio").isEmpty();
  }

  /** O {@code app_worker} faz a conferência sem poder desligar o que ela confere. */
  @Test
  void theWorkerRoleCannotChangeWhatItChecks() throws SQLException {
    List<String> refusals = new ArrayList<>();
    for (String sql :
        List.of(
            "ALTER TABLE public.control_run DISABLE TRIGGER control_run_database_time",
            DROP_DATABASE_TIME,
            replaced("control_run_database_time", "NEW"))) {
      try (Connection worker = database.connectAs("app_worker")) {
        refusals.add(EnvelopeFixtures.sqlState(() -> execute(worker, List.of(sql))));
      }
    }
    assertThat(refusals).containsOnly("42501");
    try (Connection admin = database.migrationAdministrator();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery("SELECT rolsuper FROM pg_roles WHERE rolname = CURRENT_USER")) {
      result.next();
      assertThat(result.getBoolean(1)).as("quem ataca não é superusuário").isFalse();
    }
  }
}
