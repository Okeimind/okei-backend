package io.github.okeimind.audit.verify;

import static io.github.okeimind.audit.verify.VerifyDatabase.PRODUCTION;
import static io.github.okeimind.audit.verify.VerifyDatabase.exec;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.TrailSource.Checkpoint;
import io.github.okeimind.audit.verify.VerifyDatabase.Tenant;
import io.github.okeimind.db.MigratedPostgres;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Relógio em segundo inteiro, em {@code .500} e em microssegundos. A {@code DevTsa} devolve o
 * {@code genTime} truncado no segundo, antes do {@code created_at} quando o relógio tem fração, e a
 * cadeia íntegra passa nos três casos. Um cabeçalho 6 minutos depois do {@code genTime} reprova, e
 * um {@code genTime} mais de 5 minutos antes do {@code created_at} também.
 */
@Testcontainers
class GenTimePrecisionIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static VerifyDatabase db;
  private static Tenant tenant;

  @BeforeAll
  static void start() throws SQLException {
    db = VerifyDatabase.start(POSTGRES);
    tenant = db.account(db.organization(), PRODUCTION);
  }

  @AfterAll
  static void stop() {
    if (db != null) {
      db.close();
    }
  }

  /** Dois checkpoints com eventos e um de batimento, com o relógio a partir de {@code start}. */
  private static void anchoredTrail(Instant start) throws SQLException {
    db.attack(c -> {
      try (Statement statement = c.createStatement()) {
        statement.execute("DELETE FROM public.audit_checkpoint_leaf");
        statement.execute("DELETE FROM public.audit_checkpoint");
      }
      return null;
    });
    db.clock.set(start);
    db.tsaOffset = Duration.ZERO;
    AuditScope scope = db.envelope(tenant);
    db.appendMany(tenant, scope, 2);
    db.checkpoint(PRODUCTION);
    db.clock.advance(Duration.ofMinutes(30));
    db.appendMany(tenant, scope, 2);
    db.checkpoint(PRODUCTION);
    db.clock.advance(Duration.ofHours(1));
    db.checkpoint(PRODUCTION, List.of());
  }

  private static List<Reason> reasonsOf(VerificationReport report, long id) {
    return report.checkpointFindings().stream()
        .filter(f -> f.checkpointId() == id)
        .flatMap(f -> f.reasons().stream())
        .toList();
  }

  @ParameterizedTest(name = "relógio em {0}")
  @ValueSource(
      strings = {"2026-12-19T10:00:00Z", "2026-12-19T10:00:00.500Z", "2026-12-19T10:00:00.123456Z"})
  void intactChainPassesWithTheGenTimeTruncatedToTheSecond(String start) throws SQLException {
    Instant clock = Instant.parse(start);
    anchoredTrail(clock);

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(report.checkpointFindings()).isEmpty();
    assertThat(report.passed()).isTrue();
    Checkpoint first = db.checkpoints(PRODUCTION).getFirst();
    assertThat(first.createdAt()).isEqualTo(clock.plusMillis(2));
    assertThat(first.tsaGenTime())
        .isEqualTo(first.createdAt().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
    assertThat(CheckpointHeader.formatCreatedAt(first.createdAt()))
        .isEqualTo(CheckpointHeader.formatCreatedAt(clock.plusMillis(2)));
  }

  @ParameterizedTest(name = "relógio em {0}")
  @ValueSource(
      strings = {"2026-12-19T10:00:00Z", "2026-12-19T10:00:00.500Z", "2026-12-19T10:00:00.123456Z"})
  void headerSixMinutesAfterTheGenTimeFails(String start) throws SQLException {
    anchoredTrail(Instant.parse(start));
    forgeLast(Duration.ofMinutes(6), Duration.ZERO);

    assertThat(reasonsOf(db.verify(PRODUCTION), 3)).containsExactly(Reason.STAMP_TIME_MISMATCH);
  }

  @ParameterizedTest(name = "relógio em {0}")
  @ValueSource(
      strings = {"2026-12-19T10:00:00Z", "2026-12-19T10:00:00.500Z", "2026-12-19T10:00:00.123456Z"})
  void genTimeMoreThanFiveMinutesBeforeTheCreatedAtFails(String start) throws SQLException {
    anchoredTrail(Instant.parse(start));
    forgeLast(Duration.ZERO, Duration.ofMinutes(-5).minusSeconds(2));

    assertThat(reasonsOf(db.verify(PRODUCTION), 3)).containsExactly(Reason.STAMP_TIME_MISMATCH);
  }

  /** Refaz o último checkpoint com o instante e o carimbo deslocados em relação ao original. */
  private static void forgeLast(Duration createdShift, Duration stampShift) throws SQLException {
    Checkpoint last = db.checkpoints(PRODUCTION).getLast();
    Instant created = last.createdAt().plus(createdShift);
    CheckpointHeader header =
        new CheckpointHeader(
            PRODUCTION,
            last.id(),
            created,
            last.leafCount(),
            last.merkleRoot(),
            last.prevCheckpointHash());
    byte[] token = db.stamps.stamp(header.hash(), last.createdAt().plus(stampShift));
    db.attack(c ->
        exec(
            c,
            "UPDATE public.audit_checkpoint SET created_at = ?, checkpoint_hash = ?,"
                + " tsa_token = ?, tsa_gen_time = ? WHERE environment = 'production' AND id = ?",
            Timestamp.from(created),
            header.hash(),
            token,
            Timestamp.from(TestStamps.genTimeOf(token)),
            last.id()));
  }
}
