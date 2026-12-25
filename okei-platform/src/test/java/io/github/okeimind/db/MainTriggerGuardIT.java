package io.github.okeimind.db;

import static io.github.okeimind.db.EnvelopeFixtures.update;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.ops.internal.guard.MainTriggerGuard;
import io.github.okeimind.ops.internal.guard.MainTriggerGuard.Finding;
import io.github.okeimind.ops.internal.guard.MainTriggerGuard.Item;
import io.github.okeimind.shared.UuidV7Generator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Ataques aos gatilhos do banco principal pelo administrador sem superusuário, que herda o dono das
 * tabelas, um por teste. Cada um mostra que o banco recusa o dano com a definição da migração e o
 * aceita com o desvio, tudo desfeito, e só então grava o desvio, que a conferência aponta pela
 * conexão do {@code app_worker}. O desvio é desfeito no fim, e a conferência volta a passar.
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
      List<String> apply, List<String> undo, Damage damage, String refusal, Finding expected)
      throws SQLException {
    assertThat(damageAfter(List.of(), damage)).as("com a definição da migração").isEqualTo(refusal);
    assertThat(damageAfter(apply, damage)).as("o ataque funciona").isEqualTo(PASSES);
    flagged(apply, undo, expected);
  }

  private static void flagged(List<String> apply, List<String> undo, Finding expected)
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
