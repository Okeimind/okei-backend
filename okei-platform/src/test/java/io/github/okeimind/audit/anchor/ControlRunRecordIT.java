package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static io.github.okeimind.audit.anchor.AnchorRig.SANDBOX;
import static io.github.okeimind.shared.ControlRuns.ALL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.okeimind.db.ControlRunFixture;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.privacy.Tombstone;
import io.github.okeimind.privacy.internal.keys.KeyMaintenanceSchedules;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite;
import io.github.okeimind.privacy.internal.keys.SignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.SignerKeyTombstoneRepository;
import io.github.okeimind.shared.ControlRuns;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A gravação da conclusão da conferência diária e do verificador de destruição na {@code
 * control_run}, pelo {@code app_worker}: só quando o controle termina, só pelo caminho agendado, e
 * com o instante do banco no gauge. O relógio da aplicação fica uma hora à frente.
 */
@Testcontainers
class ControlRunRecordIT {

  private static final String ANCHOR_CONFERENCE = "anchor_conference";
  private static final String DESTRUCTION_VERIFIER = "destruction_verifier";
  private static final String CONFERENCE_GAUGE = "okei.anchor.conference.last.success";
  private static final String VERIFIER_GAUGE = "okei.privacy.destruction.verifier.last.success";

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();

  private static AnchorRig rig;
  private static ControlRunFixture runs;

  private SimpleMeterRegistry registry;
  private SignerKeyRepository keys;
  private SignerKeyTombstoneRepository tombstones;

  @BeforeAll
  static void start() throws SQLException {
    rig = AnchorRig.start(MAIN);
    runs = new ControlRunFixture(rig.db.database);
  }

  @AfterAll
  static void stop() {
    if (rig != null) {
      rig.close();
    }
  }

  @BeforeEach
  void freshState() throws SQLException {
    rig.reset();
    rig.db.clock.set(Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(Duration.ofHours(1)));
    registry = new SimpleMeterRegistry();
    keys = mock(SignerKeyRepository.class);
    tombstones = mock(SignerKeyTombstoneRepository.class);
  }

  private DestructionVerifier verifier(WormPort worm) {
    return new DestructionVerifier(keys, tombstones, worm, registry, rig.db.clock, List.of());
  }

  private KeyMaintenanceSchedules schedules(DestructionVerifier verifier) {
    return new KeyMaintenanceSchedules(
        mock(KeystoreRewrite.class), verifier, new ControlRuns(rig.worker, rig.db.clock));
  }

  private static long conclusions(String control, String environment) throws SQLException {
    return runs.row(control, environment).map(ControlRunFixture.Row::conclusions).orElse(0L);
  }

  private static double recorded(String control, String environment) throws SQLException {
    return runs.row(control, environment).orElseThrow().concludedAt().getEpochSecond();
  }

  private static @Nullable Double value(SimpleMeterRegistry registry, String name, String... tags) {
    Gauge gauge = registry.find(name).tags(tags).gauge();
    return gauge == null ? null : gauge.value();
  }

  private double applicationClock() {
    return rig.db.clock.instant().getEpochSecond();
  }

  @Test
  void theConferenceRecordsOnlyItsEnvironmentWithTheDatabaseTime() throws SQLException {
    runs.concludedAgo(ANCHOR_CONFERENCE, SANDBOX, "5 hours");
    Instant sandbox = runs.row(ANCHOR_CONFERENCE, SANDBOX).orElseThrow().concludedAt();

    assertThat(rig.conference().run(PRODUCTION).outcome())
        .isEqualTo(AnchorConference.Outcome.CONFERRED);

    ControlRunFixture.Row row = runs.row(ANCHOR_CONFERENCE, PRODUCTION).orElseThrow();
    assertThat(row.conclusions()).isEqualTo(1);
    assertThat(row.secondsAgo()).isBetween(0.0, 60.0);
    assertThat(value(rig.registry, CONFERENCE_GAUGE, "environment", PRODUCTION))
        .isEqualTo(recorded(ANCHOR_CONFERENCE, PRODUCTION))
        .isLessThan(applicationClock());
    assertThat(value(rig.registry, CONFERENCE_GAUGE, "environment", SANDBOX)).isNull();
    assertThat(runs.row(ANCHOR_CONFERENCE, SANDBOX).orElseThrow().concludedAt()).isEqualTo(sandbox);
    assertThat(conclusions(ANCHOR_CONFERENCE, SANDBOX)).isEqualTo(1);
    assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isZero();
  }

  /** A WORM que não responde, ou a que derruba a conferência, não muda a linha nem o gauge. */
  @Test
  void aConferenceThatDoesNotConcludeLeavesTheRowAsItWas() throws SQLException {
    runs.concludedAgo(ANCHOR_CONFERENCE, PRODUCTION, "5 hours");
    ControlRunFixture.Row before = runs.row(ANCHOR_CONFERENCE, PRODUCTION).orElseThrow();
    SwitchableWorm worm = new SwitchableWorm(rig.worm);
    rig.worm = worm;
    worm.failReads = true;

    assertThat(rig.conference().run(PRODUCTION).outcome())
        .isEqualTo(AnchorConference.Outcome.WORM_UNAVAILABLE);
    AnchorConference broken =
        new AnchorConference(
            new JdbcAnchorStore(rig.worker),
            failing(),
            rig.compliance,
            Duration.ofMinutes(75),
            rig.db.clock,
            rig.metrics,
            new ControlRuns(rig.worker, rig.db.clock));
    assertThatThrownBy(() -> broken.run(PRODUCTION)).isInstanceOf(IllegalStateException.class);

    ControlRunFixture.Row after = runs.row(ANCHOR_CONFERENCE, PRODUCTION).orElseThrow();
    assertThat(after.concludedAt()).isEqualTo(before.concludedAt());
    assertThat(after.conclusions()).isEqualTo(before.conclusions());
    assertThat(value(rig.registry, CONFERENCE_GAUGE, "environment", PRODUCTION)).isNull();
  }

  /** WORM que falha com um erro que a conferência e o verificador não tratam. */
  private static WormPort failing() {
    return answering(() -> {
      throw new IllegalStateException("unexpected");
    });
  }

  private static WormPort answering(Runnable beforeEachCall) {
    VersionAppendingWorm delegate = new VersionAppendingWorm();
    return (WormPort)
        Proxy.newProxyInstance(
            ControlRunRecordIT.class.getClassLoader(),
            new Class<?>[] {WormPort.class},
            (proxy, method, arguments) -> {
              beforeEachCall.run();
              return method.invoke(delegate, arguments);
            });
  }

  /** Com ou sem achado: o controle é a verificação, e não o resultado dela. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theScheduledVerifierRecordsItsConclusionWithOrWithoutFindings(boolean finding)
      throws SQLException {
    if (finding) {
      UUID keyRef = UUID.randomUUID();
      when(tombstones.all())
          .thenReturn(
              Map.of(
                  keyRef,
                  new Tombstone(keyRef, rig.db.clock.instant(), DestructionReason.RETENTION)));
    }

    schedules(verifier(new VersionAppendingWorm())).verifyDestructions();

    assertThat(
            registry
                .get(DestructionVerifier.RUNS_METRIC)
                .tag("result", finding ? "failed" : "passed")
                .counter()
                .count())
        .isEqualTo(1);
    ControlRunFixture.Row row = runs.row(DESTRUCTION_VERIFIER, ALL).orElseThrow();
    assertThat(row.conclusions()).isEqualTo(1);
    assertThat(row.secondsAgo()).isBetween(0.0, 60.0);
    assertThat(value(registry, VERIFIER_GAUGE))
        .isEqualTo(recorded(DESTRUCTION_VERIFIER, ALL))
        .isLessThan(applicationClock());
    assertThat(conclusions(ANCHOR_CONFERENCE, PRODUCTION)).isZero();
  }

  @Test
  void aVerifierThatFailsLeavesTheRowAsItWas() throws SQLException {
    runs.concludedAgo(DESTRUCTION_VERIFIER, ALL, "5 hours");
    ControlRunFixture.Row before = runs.row(DESTRUCTION_VERIFIER, ALL).orElseThrow();

    schedules(verifier(failing())).verifyDestructions();

    ControlRunFixture.Row after = runs.row(DESTRUCTION_VERIFIER, ALL).orElseThrow();
    assertThat(after.concludedAt()).isEqualTo(before.concludedAt());
    assertThat(after.conclusions()).isEqualTo(before.conclusions());
    assertThat(value(registry, VERIFIER_GAUGE)).isNull();
  }

  /**
   * A verificação que um operador pede, fora do agendamento, não conta como conclusão do controle:
   * nem a linha nem o gauge mudam, e um agendador parado continua aparecendo.
   */
  @Test
  void aVerificationOnDemandDoesNotCountAsTheScheduledControl() throws SQLException {
    DestructionVerifier verifier = verifier(new VersionAppendingWorm());

    assertThat(verifier.verify().passed()).isTrue();

    assertThat(runs.row(DESTRUCTION_VERIFIER, ALL)).isEmpty();
    assertThat(value(registry, VERIFIER_GAUGE)).isNull();
  }

  /**
   * Sem poder gravar, o controle termina, o gauge avança com o relógio da aplicação e a linha fica
   * velha. O log traz só o controle, o ambiente, o resultado e a classe da exceção.
   */
  @Test
  void aFailedRecordingNeitherStopsTheControlNorTheGauge() throws Exception {
    runs.concludedAgo(ANCHOR_CONFERENCE, PRODUCTION, "5 hours");
    Logger logger = (Logger) LoggerFactory.getLogger(ControlRuns.class);
    ListAppender<ILoggingEvent> lines = new ListAppender<>();
    lines.start();
    logger.addAppender(lines);
    admin("REVOKE INSERT (control, environment) ON public.control_run FROM app_worker");
    try {
      assertThat(rig.conference().run(PRODUCTION).outcome())
          .isEqualTo(AnchorConference.Outcome.CONFERRED);
      schedules(verifier(new VersionAppendingWorm())).verifyDestructions();
    } finally {
      admin("GRANT INSERT (control, environment) ON public.control_run TO app_worker");
      logger.detachAppender(lines);
    }

    assertThat(value(rig.registry, CONFERENCE_GAUGE, "environment", PRODUCTION))
        .isEqualTo(applicationClock());
    assertThat(value(registry, VERIFIER_GAUGE)).isEqualTo(applicationClock());
    assertThat(conclusions(ANCHOR_CONFERENCE, PRODUCTION)).isEqualTo(1);
    assertThat(runs.row(ANCHOR_CONFERENCE, PRODUCTION).orElseThrow().secondsAgo())
        .isGreaterThan(17_999);
    assertThat(runs.row(DESTRUCTION_VERIFIER, ALL)).isEmpty();
    assertThat(lines.list)
        .extracting(ILoggingEvent::getFormattedMessage)
        .containsExactly(
            "control run: control=anchor_conference environment=production result=record_failed"
                + " failure=org.postgresql.util.PSQLException",
            "control run: control=destruction_verifier environment=all result=record_failed"
                + " failure=org.postgresql.util.PSQLException");
  }

  private static void admin(String sql) throws SQLException {
    try (Connection admin = rig.db.database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(sql);
    }
  }

  /** Nenhuma conexão do {@code app_worker} fica aberta durante uma chamada à WORM. */
  @Test
  void theRecordingIsOutsideEveryCallToTheWorm() throws SQLException {
    rig.envelopeWithEvents(PRODUCTION, 1);
    rig.checkpointer().run(PRODUCTION);
    AtomicInteger calls = new AtomicInteger();
    AtomicInteger open = new AtomicInteger();
    WormPort real = rig.worm;
    WormPort watched =
        (WormPort)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {WormPort.class},
                (proxy, method, arguments) -> {
                  calls.incrementAndGet();
                  open.addAndGet(rig.worker.getHikariPoolMXBean().getActiveConnections());
                  return method.invoke(real, arguments);
                });
    rig.worm = watched;

    rig.conference().run(PRODUCTION);
    schedules(verifier(watched)).verifyDestructions();

    assertThat(calls.get()).isPositive();
    assertThat(open.get()).isZero();
    assertThat(conclusions(ANCHOR_CONFERENCE, PRODUCTION)).isEqualTo(1);
    assertThat(conclusions(DESTRUCTION_VERIFIER, ALL)).isEqualTo(1);
  }
}
