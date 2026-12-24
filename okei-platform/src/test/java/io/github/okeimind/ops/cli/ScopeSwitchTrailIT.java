package io.github.okeimind.ops.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.okeimind.audit.AuditEventTypes;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.iam.operator.OperatorIdentity;
import io.github.okeimind.ops.cli.OpsToolHarness.Run;
import io.github.okeimind.tenancy.Organizations;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A troca de escopo com a trilha de verdade, pelo papel da ferramenta: eventos dos dois ambientes
 * na mesma transação, com evento também depois da volta, e a conferência adiada da cabeça que falha
 * dentro da troca, na ida e na volta, desfazendo a transação inteira.
 */
@Testcontainers
class ScopeSwitchTrailIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static OpsToolHarness tool;
  private static String operator;
  private static ConfigurableApplicationContext context;

  @BeforeAll
  static void start() {
    tool = new OpsToolHarness(MigratedPostgres.migrate(POSTGRES));
    operator = tool.run("register-operator", "--bootstrap", "--name", "Troca").value("Operador");
    context = tool.open();
  }

  @AfterAll
  static void stop() {
    context.close();
  }

  private static UUID organization() {
    return tool.run(
            "create-organization",
            "--environment",
            "production",
            "--name",
            "Troca " + UUID.randomUUID(),
            "--operator",
            operator)
        .id("Organização");
  }

  /**
   * Evento em produção, troca com evento no sandbox, volta com outro evento em produção, {@code
   * COMMIT}: três eventos, as duas cadeias coerentes. O evento depois da volta tem a conferência
   * adiada de novo pelo append e conferida no {@code COMMIT}, no escopo de produção.
   */
  @Test
  void eventInProductionThenInSandboxThenInProductionCommitsThreeChainedEvents()
      throws SQLException {
    UUID organization = organization();
    TenantContext tenants = context.getBean(TenantContext.class);
    AuditTrail audit = context.getBean(AuditTrail.class);
    OperatorIdentity identity = context.getBean(OperatorIdentity.class);
    AuditScope chain = AuditScope.organization(organization);

    tenants.run(
        TenantScope.org("production", organization),
        status ->
            identity.run(
                operator,
                () -> {
                  audit.append(chain, AuditEventTypes.ORGANIZATION_DEACTIVATED, Map.of());
                  tenants.switchScope(
                      TenantScope.org("sandbox", organization),
                      () ->
                          audit.append(chain, AuditEventTypes.ORGANIZATION_DEACTIVATED, Map.of()));
                  audit.append(chain, AuditEventTypes.ORGANIZATION_REACTIVATED, Map.of());
                }));

    assertThat(
            tool.rows(
                "SELECT environment, seq, event_type FROM public.audit_event WHERE scope_id = ?"
                    + " ORDER BY environment, seq",
                organization))
        .containsExactly(
            "production|1|organization.created",
            "production|2|credential.created",
            "production|3|organization.deactivated",
            "production|4|organization.reactivated",
            "sandbox|1|organization.deactivated");
    assertThat(
            tool.rows(
                "SELECT c.environment, c.last_seq, c.last_hash = e.hash FROM public.audit_chain c"
                    + " JOIN public.audit_event e USING (environment, scope_type, scope_id)"
                    + " WHERE c.scope_id = ? AND e.seq = c.last_seq ORDER BY 1",
                organization))
        .containsExactly("production|4|true", "sandbox|1|true");
    assertThat(
            tool.count(
                "SELECT count(*) FROM public.audit_event e LEFT JOIN public.audit_event p"
                    + " ON (p.environment, p.scope_type, p.scope_id, p.seq)"
                    + " = (e.environment, e.scope_type, e.scope_id, e.seq - 1)"
                    + " WHERE e.scope_id = ? AND e.prev_hash IS DISTINCT FROM p.hash",
                organization))
        .isZero();
  }

  /**
   * Um evento gravado sem a cabeça avançar (isca por SQL direto com o papel da ferramenta) faz a
   * conferência falhar dentro da troca: na ida, ainda em produção; na volta, no sandbox. A
   * transação inteira é desfeita: o estado da organização não muda e nenhum evento fica em nenhum
   * ambiente. O canário no payload da isca não aparece na exceção nem no log.
   */
  @ParameterizedTest
  @ValueSource(strings = {"production", "sandbox"})
  void failedHeadCheckInsideTheSwitchUndoesTheWholeTransaction(String broken) throws SQLException {
    UUID organization = organization();
    List<Long> before = tool.footprint();
    TenantContext tenants = context.getBean(TenantContext.class);
    AuditTrail audit = context.getBean(AuditTrail.class);
    OperatorIdentity identity = context.getBean(OperatorIdentity.class);
    Organizations organizations = context.getBean(Organizations.class);
    JdbcTemplate jdbc = new JdbcTemplate(context.getBean(DataSource.class));
    AuditScope chain = AuditScope.organization(organization);
    String canary = "canario-" + UUID.randomUUID();
    Runnable orphan =
        () ->
            jdbc.update(
                "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
                    + " organization_id, event_type, occurred_at, actor_type, actor_id, prev_hash,"
                    + " hash, payload) SELECT c.environment, c.scope_type, c.scope_id,"
                    + " c.last_seq + 1, c.organization_id, 'organization.deactivated', now(),"
                    + " 'operator', ?, c.last_hash, repeat('a', 64), jsonb_build_object('x',"
                    + " ?::text) FROM public.audit_chain c",
                UUID.fromString(operator),
                canary);

    Throwable failure;
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    logs.start();
    root.addAppender(logs);
    try {
      failure =
          catchThrowable(() ->
              tenants.run(
                  TenantScope.org("production", organization),
                  status ->
                      identity.run(
                          operator,
                          () -> {
                            organizations.changeStatus(
                                organization, Organizations.Status.DEACTIVATED);
                            if (broken.equals("production")) {
                              orphan.run();
                            } else {
                              audit.append(
                                  chain, AuditEventTypes.ORGANIZATION_DEACTIVATED, Map.of());
                            }
                            tenants.switchScope(
                                TenantScope.org("sandbox", organization),
                                () -> {
                                  if (broken.equals("sandbox")) {
                                    // Como o append faz: adia a conferência antes do evento.
                                    jdbc.execute(
                                        "SET CONSTRAINTS public.audit_event_head_covers"
                                            + " DEFERRED");
                                    orphan.run();
                                  }
                                  return null;
                                });
                          })));
    } finally {
      root.detachAppender(logs);
    }

    assertThat(failure).isNotNull();
    assertThat(OpsCommands.sqlState(failure)).isEqualTo("AT004");
    assertThat(tool.rows("SELECT status FROM public.organization WHERE id = ?", organization))
        .containsExactly("active");
    assertThat(tool.footprint()).isEqualTo(before);
    StringBuilder texts = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      texts.append(cause).append('\n');
    }
    assertThat(texts.toString()).doesNotContain(canary);
    assertThat(logs.list)
        .extracting(event ->
            event.getFormattedMessage()
                + (event.getThrowableProxy() == null ? "" : event.getThrowableProxy().getMessage()))
        .noneMatch(line -> line.contains(canary));
  }

  /**
   * Pela ferramenta inteira, com uma restrição adiada de teste que recusa o evento de um dos
   * ambientes: a desativação sai com 5, e nada fica gravado.
   */
  @ParameterizedTest
  @ValueSource(strings = {"production", "sandbox"})
  void failedDeferredCheckThroughTheWholeToolWritesNothing(String broken) throws SQLException {
    UUID organization = organization();
    admin(
        "CREATE FUNCTION public.test_refuse_event() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
            + " IF NEW.environment = '"
            + broken
            + "' THEN RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001'; END IF; RETURN NULL;"
            + " END $$",
        "CREATE CONSTRAINT TRIGGER test_refuse_event AFTER INSERT ON public.audit_event"
            + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW"
            + " EXECUTE FUNCTION public.test_refuse_event()");
    List<Long> before = tool.footprint();
    Run run;
    try {
      run =
          tool.run(
              "deactivate-organization",
              "--organization",
              organization.toString(),
              "--operator",
              operator);
    } finally {
      admin(
          "DROP TRIGGER test_refuse_event ON public.audit_event",
          "DROP FUNCTION public.test_refuse_event()");
    }

    assertThat(run.exit()).isEqualTo(ExitCode.WRITE_FAILED);
    assertThat(run.out()).isEmpty();
    assertThat(tool.footprint()).isEqualTo(before);
    assertThat(tool.rows("SELECT status FROM public.organization WHERE id = ?", organization))
        .containsExactly("active");
  }

  private static void admin(String... statements) throws SQLException {
    try (Connection admin = tool.database().admin();
        Statement statement = admin.createStatement()) {
      for (String sql : statements) {
        statement.execute(sql);
      }
    }
  }
}
