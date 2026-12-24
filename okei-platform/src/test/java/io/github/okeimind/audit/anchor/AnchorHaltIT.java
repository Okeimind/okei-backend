package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static io.github.okeimind.audit.anchor.AnchorRig.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.anchor.Checkpointer.Alerted;
import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.audit.anchor.Checkpointer.Round;
import io.github.okeimind.audit.verify.TrailSource.Event;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Parada persistente: a divergência grava a parada em tabela própria, e nenhum checkpoint do
 * ambiente é gravado enquanto ela não tiver reconhecimento, nem na rodada seguinte, nem por outra
 * instância, nem depois de um reinício. Cada rodada parada reemite o alerta e repete a conferência
 * das folhas do checkpoint regravado. O reconhecimento só entra pela credencial administrativa; a
 * parada de um ambiente não para o outro.
 */
@Testcontainers
class AnchorHaltIT {

  @Container
  private static final PostgreSQLContainer POSTGRES =
      io.github.okeimind.db.MigratedPostgres.newContainer();

  private static AnchorRig rig;

  private AuditScope a;
  private AuditScope b;

  @BeforeAll
  static void start() throws SQLException {
    rig = AnchorRig.start(POSTGRES);
  }

  @AfterAll
  static void stop() {
    if (rig != null) {
      rig.close();
    }
  }

  @BeforeEach
  void twoCheckpoints() throws SQLException {
    rig.reset();
    a = rig.envelopeWithEvents(PRODUCTION, 3);
    b = rig.envelopeWithEvents(PRODUCTION, 2);
    rig.checkpointer().run(PRODUCTION);
    rig.append(a, 2);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(2);
  }

  /**
   * O caso do último checkpoint apagado com um evento coberto alterado: a primeira rodada regrava e
   * para; as três seguintes encontram o banco igual à WORM e, sem a parada, gravariam o próximo
   * checkpoint sobre a cadeia reescrita. Nenhuma grava, e cada uma reemite o alerta.
   */
  @Test
  void restoredLeafMismatchStopsTheFollowingThreeRounds() throws SQLException {
    restoredLeafMismatch();
    for (int round = 0; round < 3; round++) {
      rig.append(b, 1);
      rig.db.clock.advance(Duration.ofMinutes(5));
      Round halted = rig.checkpointer().run(PRODUCTION);
      assertThat(halted.outcome()).as("round %d", round).isEqualTo(Outcome.HALTED);
      assertThat(halted.steps())
          .containsExactly(
              new Alerted(AnchorAlert.DIVERGENCE, 2, HaltReason.RESTORED_LEAF_MISMATCH));
      assertThat(halted.written()).isNull();
    }
    assertThat(rig.ids(PRODUCTION)).containsExactly(1L, 2L);
    assertThat(rig.worm.list("checkpoints/production/")).hasSize(2);
    assertThat(rig.halts(PRODUCTION)).containsExactly("restored_leaf_mismatch 2");
    assertThat(
            rig.registry.get(AnchorMetrics.HALTED).tag("environment", PRODUCTION).gauge().value())
        .isEqualTo(1.0);
  }

  /** A parada vale para outra instância, com outro pool, e depois de um reinício do worker. */
  @Test
  void haltHoldsForAnotherInstanceAndAfterARestart() throws SQLException {
    restoredLeafMismatch();
    rig.append(b, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));

    HikariDataSource other = rig.workerPool(2);
    Round another = rig.checkpointer(other, Checkpointer.Hooks.NONE).run(PRODUCTION);
    assertThat(another.outcome()).isEqualTo(Outcome.HALTED);
    other.close();

    HikariDataSource restarted = rig.workerPool(2);
    AnchorMetrics fresh =
        new AnchorMetrics(
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), rig.db.clock);
    Checkpointer afterRestart =
        new Checkpointer(
            new JdbcAnchorStore(restarted),
            rig.worm,
            rig.timestamps,
            rig.db.clock,
            fresh,
            Checkpointer.Hooks.NONE);
    assertThat(afterRestart.run(PRODUCTION).outcome()).isEqualTo(Outcome.HALTED);
    assertThat(rig.ids(PRODUCTION)).containsExactly(1L, 2L);
  }

  /**
   * Depois do reconhecimento, a rodada seguinte relê a WORM e o banco. Com a cauda ainda apagada, a
   * divergência continua e grava uma parada nova; com o checkpoint regravado, banco e WORM conferem
   * e o job volta a gravar.
   */
  @Test
  void afterTheAcknowledgementTheNextRoundRereadsAndHaltsAgainWhileTheDivergenceContinues()
      throws SQLException {
    rig.deleteCheckpoint(PRODUCTION, 2);
    rig.deleteCheckpoint(PRODUCTION, 1);
    rig.append(b, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).outcome()).isEqualTo(Outcome.HALTED);
    assertThat(rig.halts(PRODUCTION)).containsExactly("checkpoints_missing 2");

    rig.acknowledge(PRODUCTION);
    rig.db.clock.advance(Duration.ofMinutes(1));
    Round again = rig.checkpointer().run(PRODUCTION);

    assertThat(again.outcome()).isEqualTo(Outcome.HALTED);
    assertThat(again.steps())
        .containsExactly(new Alerted(AnchorAlert.DIVERGENCE, 2, HaltReason.CHECKPOINTS_MISSING));
    assertThat(rig.halts(PRODUCTION))
        .containsExactly("checkpoints_missing 2", "checkpoints_missing 2");
    assertThat(rig.ids(PRODUCTION)).isEmpty();
  }

  @Test
  void acknowledgedRestoredCheckpointLetsTheJobGoOn() throws SQLException {
    restoredLeafMismatch();
    rig.acknowledge(PRODUCTION);
    rig.append(b, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(round.written().id()).isEqualTo(3);
    assertThat(
            rig.registry.get(AnchorMetrics.HALTED).tag("environment", PRODUCTION).gauge().value())
        .isZero();
  }

  /**
   * Nenhum papel de runtime insere reconhecimento: o app_worker recebe 42501 ao reconhecer, ao
   * alterar e ao apagar uma parada, e ao alterar ou apagar um checkpoint.
   */
  @Test
  void workerRoleCannotAcknowledgeNorRemoveAHalt() throws SQLException {
    restoredLeafMismatch();
    UUID halt;
    try (Connection admin = rig.db.database.admin();
        Statement statement = admin.createStatement();
        var row = statement.executeQuery("SELECT id FROM public.audit_anchor_halt")) {
      row.next();
      halt = row.getObject(1, UUID.class);
    }
    List<String> attempts =
        List.of(
            "INSERT INTO public.audit_anchor_halt_ack (environment, halt_id, operator_id,"
                + " acknowledged_at) VALUES ('production', ?, gen_random_uuid(), now())",
            "UPDATE public.audit_anchor_halt SET reason = 'extra_version' WHERE id = ?",
            "DELETE FROM public.audit_anchor_halt WHERE id = ?",
            "UPDATE public.audit_checkpoint SET worm_version_id = 'x' WHERE ?::uuid IS NOT NULL",
            "DELETE FROM public.audit_checkpoint_leaf WHERE ?::uuid IS NOT NULL");
    for (String sql : attempts) {
      for (String role : List.of("app_worker", "app_api", "app_seal", "app_validator")) {
        try (Connection connection = rig.db.database.connectAs(role);
            PreparedStatement statement = connection.prepareStatement(sql)) {
          statement.setObject(1, halt);
          assertThatThrownBy(statement::executeUpdate)
              .as(role + ": " + sql)
              .isInstanceOfSatisfying(
                  SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
        }
      }
    }
    try (Connection admin = rig.db.database.admin();
        Statement statement = admin.createStatement()) {
      assertThatThrownBy(() -> statement.execute("DELETE FROM public.audit_checkpoint_leaf"))
          .as("o gatilho recusa até para o administrador")
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("AT005"));
      assertThatThrownBy(() -> statement.execute("TRUNCATE public.audit_checkpoint CASCADE"))
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("AT005"));
      assertThatThrownBy(
              () -> statement.execute("UPDATE public.audit_checkpoint SET worm_version_id = 'x'"))
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("AT005"));
    }
    assertThat(rig.halts(PRODUCTION)).containsExactly("restored_leaf_mismatch 2");
  }

  /**
   * Paradas e reconhecimentos são só de inserção também para o dono ({@code app_migrator}) e para o
   * administrador: {@code UPDATE}, {@code DELETE} e {@code TRUNCATE} recebem {@code AT005} nas duas
   * tabelas. O reconhecimento pela credencial administrativa continua entrando.
   */
  @Test
  void haltAndAcknowledgementAreAppendOnlyForTheOwnerAndTheAdministrator() throws SQLException {
    restoredLeafMismatch();
    rig.acknowledge(PRODUCTION);
    assertThat(count("audit_anchor_halt_ack")).isEqualTo(1);
    List<String> attempts =
        List.of(
            "UPDATE public.audit_anchor_halt SET reason = 'extra_version'",
            "DELETE FROM public.audit_anchor_halt",
            "TRUNCATE public.audit_anchor_halt CASCADE",
            "UPDATE public.audit_anchor_halt_ack SET operator_id = gen_random_uuid()",
            "DELETE FROM public.audit_anchor_halt_ack",
            "TRUNCATE public.audit_anchor_halt_ack");
    for (String role : List.of("admin", "app_migrator")) {
      for (String sql : attempts) {
        try (Connection connection =
                role.equals("admin") ? rig.db.database.admin() : rig.db.database.connectAs(role);
            Statement statement = connection.createStatement()) {
          assertThatThrownBy(() -> statement.execute(sql))
              .as(role + ": " + sql)
              .isInstanceOfSatisfying(
                  SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("AT005"));
        }
      }
    }
    assertThat(rig.halts(PRODUCTION)).containsExactly("restored_leaf_mismatch 2");
    assertThat(count("audit_anchor_halt_ack")).isEqualTo(1);
  }

  /**
   * O ataque do gate: parada gravada e o administrador tentando apagá-la. O gatilho recusa, a
   * parada fica de pé e a rodada seguinte não grava. O limite declarado: com o modo réplica do
   * superusuário ({@code session_replication_role}), o gatilho não dispara, a parada some e o job
   * volta a gravar; quem detecta é a verificação completa.
   */
  @Test
  void haltDeletedByTheAdministratorStaysAndTheNextRoundDoesNotWrite() throws SQLException {
    restoredLeafMismatch();
    try (Connection admin = rig.db.database.admin();
        PreparedStatement statement =
            admin.prepareStatement("DELETE FROM public.audit_anchor_halt WHERE environment = ?")) {
      statement.setString(1, PRODUCTION);
      assertThatThrownBy(statement::executeUpdate)
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("AT005"));
    }
    rig.append(b, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).outcome()).isEqualTo(Outcome.HALTED);
    assertThat(rig.halts(PRODUCTION)).containsExactly("restored_leaf_mismatch 2");
    assertThat(rig.ids(PRODUCTION)).containsExactly(1L, 2L);

    rig.db.attack(admin ->
        io.github.okeimind.audit.verify.VerifyDatabase.exec(
            admin, "DELETE FROM public.audit_anchor_halt WHERE environment = ?", PRODUCTION));
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).outcome())
        .as("limite: o modo réplica desliga o gatilho")
        .isEqualTo(Outcome.WRITTEN);
    assertThat(rig.db.verify(PRODUCTION).passed()).isFalse();
  }

  /** O operador de um reconhecimento não é trocado, nem pelo administrador. */
  @Test
  void operatorOfAnAcknowledgementCannotBeSwapped() throws SQLException {
    restoredLeafMismatch();
    rig.acknowledge(PRODUCTION);
    String before = operators();
    try (Connection admin = rig.db.database.admin();
        Statement statement = admin.createStatement()) {
      assertThatThrownBy(() ->
              statement.executeUpdate(
                  "UPDATE public.audit_anchor_halt_ack SET operator_id = gen_random_uuid()"))
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("AT005"));
    }
    assertThat(operators()).isEqualTo(before);
  }

  private static long count(String table) throws SQLException {
    try (Connection admin = rig.db.database.admin();
        Statement statement = admin.createStatement();
        var row = statement.executeQuery("SELECT count(*) FROM public." + table)) {
      row.next();
      return row.getLong(1);
    }
  }

  private static String operators() throws SQLException {
    try (Connection admin = rig.db.database.admin();
        Statement statement = admin.createStatement();
        var row =
            statement.executeQuery(
                "SELECT string_agg(operator_id::text, ',' ORDER BY halt_id)"
                    + " FROM public.audit_anchor_halt_ack")) {
      row.next();
      return row.getString(1);
    }
  }

  /** Com {@code production} parado, o {@code sandbox} segue gravando, pela mesma rodada do job. */
  @Test
  void haltOfOneEnvironmentDoesNotStopTheOther() throws SQLException {
    restoredLeafMismatch();
    AuditScope other = rig.envelopeWithEvents(SANDBOX, 1);
    Checkpointer checkpointer = rig.checkpointer();
    AnchorJob job = new AnchorJob(checkpointer);

    for (int round = 0; round < 2; round++) {
      rig.db.clock.advance(Duration.ofMinutes(5));
      job.checkpoint();
      rig.append(other, 1);
      rig.append(b, 1);
    }

    assertThat(rig.ids(PRODUCTION)).containsExactly(1L, 2L);
    assertThat(rig.ids(SANDBOX)).containsExactly(1L, 2L);
    assertThat(rig.halts(SANDBOX)).isEmpty();
    assertThat(rig.registry.get(AnchorMetrics.HALTED).tag("environment", SANDBOX).gauge().value())
        .isZero();
    assertThat(
            rig.registry.get(AnchorMetrics.HALTED).tag("environment", PRODUCTION).gauge().value())
        .isEqualTo(1.0);
    assertThat(rig.db.verify(SANDBOX).passed()).isTrue();
  }

  /** O último checkpoint apagado e um evento coberto alterado: a rodada regrava e para. */
  private void restoredLeafMismatch() throws SQLException {
    rig.deleteCheckpoint(PRODUCTION, 2);
    List<Event> events = new ArrayList<>(rig.db.events(PRODUCTION, a));
    Event last = events.removeLast();
    events.add(
        new Event(
            last.seq(),
            last.organizationId(),
            last.accountId(),
            last.prevHash(),
            last.hash(),
            last.type(),
            last.occurredAt(),
            last.actorType(),
            last.actorId(),
            last.onBehalfOf(),
            "{\"n\": 777}"));
    rig.db.rewrite(PRODUCTION, a, events);
    rig.db.clock.advance(Duration.ofMinutes(5));
    Round round = rig.checkpointer().run(PRODUCTION);
    assertThat(round.outcome()).isEqualTo(Outcome.HALTED);
    assertThat(round.haltReason()).isEqualTo(HaltReason.RESTORED_LEAF_MISMATCH);
  }
}
