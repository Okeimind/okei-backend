package io.github.okeimind.webhooks;

import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_CREATED;
import static io.github.okeimind.audit.AuditEventTypes.OTP_SENT;
import static io.github.okeimind.audit.AuditEventTypes.SIGNER_ADDED;
import static io.github.okeimind.webhooks.OutboxFixtures.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.webhooks.OutboxFixtures.Tenant;
import io.github.okeimind.webhooks.OutboxRejectedException.Reason;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.UnexpectedRollbackException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Atomicidade entre o negócio, a trilha e o outbox, pela aplicação real com o papel da API: o
 * {@code ROLLBACK} não deixa nada, o {@code COMMIT} deixa os três, e a queda da conexão em cada
 * ponto da transação, encerrada pelo servidor ou com o {@code COMMIT} perdido pelo proxy, deixa o
 * estado fixo abaixo. Em nenhum caso há trilha sem outbox para tipo de webhook, nem outbox sem
 * trilha, e o log não traz nada do payload. A recusa do escritor capturada por quem chama também
 * desfaz a transação.
 */
@Testcontainers
class OutboxAtomicityIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final SecureRandom RANDOM = new SecureRandom();

  private static MigratedPostgres database;
  private static CommitProxy proxy;
  private static OutboxApp app;
  private static Tenant tenant;

  /** Ponto da transação em que a conexão cai. */
  enum Crash {
    /** O servidor encerra a conexão depois da linha de negócio e antes da trilha. */
    BEFORE_THE_TRAIL,
    /** O servidor encerra a conexão entre a trilha e o outbox. */
    BETWEEN_THE_TRAIL_AND_THE_OUTBOX,
    /** O servidor encerra a conexão depois do outbox e antes do {@code COMMIT}. */
    AFTER_THE_OUTBOX,
    /** O proxy não entrega o {@code COMMIT} ao servidor e fecha a conexão. */
    COMMIT_NOT_REACHING_THE_SERVER,
    /** O servidor executa o {@code COMMIT} e o proxy perde a confirmação. */
    COMMIT_CONFIRMATION_LOST
  }

  @BeforeAll
  static void start() throws Exception {
    database = MigratedPostgres.migrate(POSTGRES);
    proxy = new CommitProxy(POSTGRES.getHost(), POSTGRES.getMappedPort(5432));
    // Sem comando preparado no servidor: o texto do COMMIT passa pelo proxy em toda transação.
    String url = "jdbc:postgresql://127.0.0.1:" + proxy.port() + "/okei?prepareThreshold=0";
    app = OutboxApp.start(url, database, "app_api", 1);
    tenant = OutboxFixtures.account(database, OutboxFixtures.organization(database), PRODUCTION);
  }

  @AfterAll
  static void stop() throws Exception {
    if (app != null) {
      app.close();
    }
    if (proxy != null) {
      proxy.close();
    }
  }

  /** Estado do envelope: linha de negócio, eventos de trilha e linhas de outbox. */
  record State(long envelopes, long trail, long outbox, long trailWithoutOutbox, long orphans) {}

  private static State state(UUID envelope) throws SQLException {
    try (Connection admin = database.admin()) {
      return new State(
          OutboxFixtures.count(
              admin, "SELECT count(*) FROM public.envelope WHERE id = ?", envelope),
          OutboxFixtures.count(
              admin,
              "SELECT count(*) FROM public.audit_event WHERE scope_type = 'envelope'"
                  + " AND scope_id = ?",
              envelope),
          OutboxFixtures.count(
              admin, "SELECT count(*) FROM public.outbox_event WHERE envelope_id = ?", envelope),
          OutboxFixtures.count(
              admin,
              "SELECT count(*) FROM public.audit_event e WHERE e.scope_type = 'envelope'"
                  + " AND e.scope_id = ? AND e.event_type = ANY (?) AND NOT EXISTS ("
                  + "SELECT 1 FROM public.outbox_event o WHERE o.envelope_id = e.scope_id"
                  + " AND o.sequence = e.seq AND o.type = e.event_type)",
              envelope,
              admin.createArrayOf(
                  "text", OutboxFixtures.WEBHOOK_TYPES.keySet().toArray(String[]::new))),
          OutboxFixtures.count(
              admin,
              "SELECT count(*) FROM public.outbox_event o WHERE o.envelope_id = ? AND NOT EXISTS"
                  + " (SELECT 1 FROM public.audit_event e WHERE e.scope_type = 'envelope'"
                  + " AND e.scope_id = o.envelope_id AND e.seq = o.sequence"
                  + " AND e.event_type = o.type)",
              envelope));
    }
  }

  /**
   * A transação de negócio inteira: o envelope, a cabeça da trilha, o {@code envelope.created} na
   * trilha e no outbox e o {@code otp.sent} na trilha e no outbox, com o destino mascarado dado. O
   * gancho roda em cada ponto.
   */
  private static void business(UUID envelope, String masked, Crash crash, boolean rollback) {
    UUID signer = UUID.randomUUID();
    app.tenants()
        .run(
            tenant.account(),
            status ->
                ActorContext.run(
                    tenant.actor(),
                    () -> {
                      insertEnvelope(envelope);
                      app.trail().startChain(AuditScope.envelope(envelope));
                      at(crash, Crash.BEFORE_THE_TRAIL);
                      AppendedEvent created =
                          app.trail()
                              .append(AuditScope.envelope(envelope), ENVELOPE_CREATED, Map.of());
                      at(crash, Crash.BETWEEN_THE_TRAIL_AND_THE_OUTBOX);
                      app.outbox()
                          .outbox(created, OutboxFixtures.envelopePayload().status("in_progress"));
                      AppendedEvent sent =
                          app.trail()
                              .append(
                                  AuditScope.envelope(envelope),
                                  OTP_SENT,
                                  OutboxFixtures.trailData(OTP_SENT, signer));
                      app.outbox()
                          .outbox(
                              sent,
                              OutboxFixtures.signerPayload(signer)
                                  .channel("email")
                                  .maskedDestination(masked));
                      at(crash, Crash.AFTER_THE_OUTBOX);
                      if (crash == Crash.COMMIT_NOT_REACHING_THE_SERVER) {
                        proxy.arm(CommitProxy.Mode.DROP_COMMIT);
                      }
                      if (crash == Crash.COMMIT_CONFIRMATION_LOST) {
                        proxy.arm(CommitProxy.Mode.LOSE_REPLY);
                      }
                      if (rollback) {
                        status.setRollbackOnly();
                      }
                    }));
  }

  private static void insertEnvelope(UUID envelope) {
    Connection connection = DataSourceUtils.getConnection(app.dataSource());
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO public.envelope (id, organization_id, account_id, environment,"
                + " signing_order, allows_refusal, otp_moment, status, created_at,"
                + " status_changed_at, version) VALUES (?, ?, ?, ?, 'parallel', true,"
                + " 'before_signing', 'in_progress', now(), now(), 1)")) {
      statement.setObject(1, envelope);
      statement.setObject(2, tenant.organizationId());
      statement.setObject(3, tenant.accountId());
      statement.setString(4, tenant.environment());
      statement.executeUpdate();
    } catch (SQLException e) {
      throw new IllegalStateException(e.getSQLState());
    }
  }

  /** No ponto pedido, o servidor encerra a conexão da transação. */
  private static void at(Crash crash, Crash point) {
    if (crash != point) {
      return;
    }
    int pid = app.jdbc().queryForObject("SELECT pg_backend_pid()", Integer.class);
    try (Connection admin = database.admin()) {
      OutboxFixtures.rows(admin, "SELECT pg_terminate_backend(?)", pid);
      for (int i = 0; i < 500; i++) {
        if (OutboxFixtures.count(admin, "SELECT count(*) FROM pg_stat_activity WHERE pid = ?", pid)
            == 0) {
          return;
        }
        Thread.onSpinWait();
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e.getSQLState());
    }
  }

  private static String masked() {
    return "q" + (100_000 + RANDOM.nextInt(900_000)) + "***@example.com";
  }

  @Test
  void rollbackLeavesNothingAndCommitLeavesTheThree() throws Exception {
    UUID undone = OutboxFixtures.v7();
    business(undone, masked(), null, true);
    assertThat(state(undone)).isEqualTo(new State(0, 0, 0, 0, 0));

    UUID kept = OutboxFixtures.v7();
    business(kept, masked(), null, false);
    assertThat(state(kept)).isEqualTo(new State(1, 2, 2, 0, 0));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Crash.class)
  void crashAtEachPointLeavesTheFixedState(Crash crash) throws Exception {
    UUID envelope = OutboxFixtures.v7();
    String masked = masked();
    List<String> lines = new ArrayList<>();
    try (CapturedLogs captured = CapturedLogs.start()) {
      assertThatThrownBy(() -> business(envelope, masked, crash, false))
          .isInstanceOf(RuntimeException.class);
      lines.addAll(captured.lines());
    }

    State expected =
        switch (crash) {
          case BEFORE_THE_TRAIL,
              BETWEEN_THE_TRAIL_AND_THE_OUTBOX,
              AFTER_THE_OUTBOX,
              COMMIT_NOT_REACHING_THE_SERVER ->
              new State(0, 0, 0, 0, 0);
          case COMMIT_CONFIRMATION_LOST -> new State(1, 2, 2, 0, 0);
        };
    assertThat(state(envelope)).as(crash.name()).isEqualTo(expected);
    assertThat(String.join("", lines)).doesNotContain(masked);

    // A aplicação continua gravando depois da queda.
    UUID next = OutboxFixtures.v7();
    business(next, masked(), null, false);
    assertThat(state(next)).isEqualTo(new State(1, 2, 2, 0, 0));
  }

  /**
   * Recusa do escritor antes do SQL que quem chama captura antes de seguir até o {@code COMMIT}.
   */
  enum CaughtRefusal {
    UNKNOWN_FIELD,
    MISSING_FIELD,
    INVALID_FIELD,
    NOT_WEBHOOK_TYPE,
    NOT_ENVELOPE_SCOPE
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(CaughtRefusal.class)
  void refusalCaughtByTheCallerStillUndoesTheTransaction(CaughtRefusal refusal) throws Exception {
    // Quem chama grava a trilha, captura a recusa do escritor e segue: a transação foi marcada
    // para desfazer, o COMMIT vira ROLLBACK e não sobra evento de trilha sem outbox.
    UUID envelope = OutboxFixtures.v7();
    UUID signer = UUID.randomUUID();
    List<Reason> caught = new ArrayList<>();
    assertThatThrownBy(() ->
            app.tenants()
                .run(
                    tenant.account(),
                    status ->
                        ActorContext.run(
                            tenant.actor(),
                            () -> {
                              insertEnvelope(envelope);
                              app.trail().startChain(AuditScope.envelope(envelope));
                              AppendedEvent created =
                                  app.trail()
                                      .append(
                                          AuditScope.envelope(envelope),
                                          ENVELOPE_CREATED,
                                          Map.of());
                              AppendedEvent target =
                                  switch (refusal) {
                                    case NOT_WEBHOOK_TYPE ->
                                        app.trail()
                                            .append(
                                                AuditScope.envelope(envelope),
                                                SIGNER_ADDED,
                                                OutboxFixtures.trailData(SIGNER_ADDED, signer));
                                    case NOT_ENVELOPE_SCOPE ->
                                        new AppendedEvent(
                                            created.environment(),
                                            AuditScope.account(tenant.accountId()),
                                            created.seq(),
                                            created.hash(),
                                            created.type());
                                    default -> created;
                                  };
                              OutboxPayload payload =
                                  switch (refusal) {
                                    case UNKNOWN_FIELD ->
                                        OutboxFixtures.envelopePayload()
                                            .status("in_progress")
                                            .channel("email");
                                    case MISSING_FIELD -> OutboxPayload.empty();
                                    case INVALID_FIELD ->
                                        OutboxFixtures.envelopePayload().status("viewed");
                                    default ->
                                        OutboxFixtures.envelopePayload().status("in_progress");
                                  };
                              try {
                                app.outbox().outbox(target, payload);
                              } catch (OutboxRejectedException e) {
                                caught.add(e.reason());
                              }
                            })))
        .isInstanceOf(UnexpectedRollbackException.class);
    assertThat(caught).containsExactly(Reason.valueOf(refusal.name()));
    assertThat(state(envelope)).isEqualTo(new State(0, 0, 0, 0, 0));

    // Controle: a mesma transação sem a recusa confirma o envelope, a trilha e o outbox.
    UUID next = OutboxFixtures.v7();
    business(next, masked(), null, false);
    assertThat(state(next)).isEqualTo(new State(1, 2, 2, 0, 0));
  }
}
