package io.github.okeimind.audit.verify;

import static io.github.okeimind.audit.verify.VerifyDatabase.PRODUCTION;
import static io.github.okeimind.audit.verify.VerifyDatabase.SANDBOX;
import static io.github.okeimind.audit.verify.VerifyDatabase.exec;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.TrailSource.Checkpoint;
import io.github.okeimind.audit.verify.TrailSource.Event;
import io.github.okeimind.audit.verify.VerifyDatabase.Tenant;
import io.github.okeimind.db.MigratedPostgres;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Checkpoints gravados pelo montador dos testes e atacados pelo administrador do banco, com a
 * cadeia recalculada sempre que o atacante consegue recalculá-la: reescritas consistentes, folha e
 * checkpoint refeitos, checkpoint apagado, escopo apagado por inteiro, âncora de um ambiente usada
 * no outro, regras do {@code genTime} e os dois limites do modo só com o banco. Cada teste parte da
 * trilha e da âncora vazias, e o controle com tudo íntegro passa antes de cada ataque.
 */
@Testcontainers
class CheckpointVerifierIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static VerifyDatabase db;
  private static Tenant tenant;
  private static Tenant sandboxTenant;

  @BeforeAll
  static void start() throws SQLException {
    db = VerifyDatabase.start(POSTGRES);
    UUID organization = db.organization();
    tenant = db.account(organization, PRODUCTION);
    sandboxTenant = db.account(organization, SANDBOX);
  }

  @AfterAll
  static void stop() {
    if (db != null) {
      db.close();
    }
  }

  @BeforeEach
  void emptyTrailAndAnchor() throws SQLException {
    db.attack(c -> {
      try (Statement statement = c.createStatement()) {
        statement.execute("DELETE FROM public.audit_checkpoint_leaf");
        statement.execute("DELETE FROM public.audit_checkpoint");
        statement.execute("DELETE FROM public.audit_event");
        statement.execute("DELETE FROM public.audit_chain");
      }
      return null;
    });
    db.clock.set(VerifyDatabase.START);
    db.tsaOffset = Duration.ZERO;
  }

  private static VerificationReport assertPasses(String environment) throws SQLException {
    VerificationReport report = db.verify(environment);
    assertThat(report.checkpointFindings()).as("controle: checkpoints").isEmpty();
    assertThat(report.passed()).as("controle: %s íntegro", environment).isTrue();
    return report;
  }

  private static List<Reason> reasonsOf(VerificationReport report, long id) {
    return report.checkpointFindings().stream()
        .filter(f -> f.checkpointId() == id)
        .flatMap(f -> f.reasons().stream())
        .toList();
  }

  private static Set<Reason> findingsOf(VerificationReport report, AuditScope scope) {
    Set<Reason> reasons = new HashSet<>();
    report.scope(scope).orElseThrow().findings().forEach(f -> reasons.add(f.reason()));
    return reasons;
  }

  // Reescrita consistente, só com o banco

  /** Dois escopos com 8 eventos cada, os dois no checkpoint 1. */
  private record TwoScopes(AuditScope target, AuditScope other) {}

  private static TwoScopes twoAnchoredScopes() throws SQLException {
    AuditScope target = db.envelope(tenant);
    AuditScope other = db.envelope(tenant);
    db.appendMany(tenant, target, 8);
    db.appendMany(tenant, other, 8);
    db.checkpoint(PRODUCTION);
    assertPasses(PRODUCTION);
    return new TwoScopes(target, other);
  }

  enum Rewrite {
    DELETE(Reason.ANCHORED_EVENT_MISSING),
    ALTER(Reason.ANCHORED_HEAD_MISMATCH),
    INSERT(Reason.ANCHORED_HEAD_MISMATCH),
    REORDER(Reason.ANCHORED_HEAD_MISMATCH);

    final Reason reason;

    Rewrite(Reason reason) {
      this.reason = reason;
    }

    UnaryOperator<List<Event>> edit() {
      return events -> {
        List<Event> edited = new ArrayList<>(events);
        switch (this) {
          case DELETE -> edited.remove(3);
          case ALTER -> edited.set(3, MemoryAnchor.withPayload(edited.get(3), "{\"n\": 44}"));
          case INSERT -> edited.add(3, MemoryAnchor.withPayload(edited.get(3), "{\"forged\": 1}"));
          case REORDER -> {
            Event fourth = edited.get(3);
            edited.set(3, edited.get(4));
            edited.set(4, fourth);
          }
        }
        return edited;
      };
    }
  }

  @ParameterizedTest
  @EnumSource(Rewrite.class)
  void consistentRewriteIsCaughtOnlyByTheAnchorAndTheOtherScopeStaysApproved(Rewrite rewrite)
      throws SQLException {
    TwoScopes scopes = twoAnchoredScopes();
    db.rewrite(
        PRODUCTION, scopes.target(), rewrite.edit().apply(db.events(PRODUCTION, scopes.target())));

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(report.checkpointFindings()).isEmpty();
    ScopeResult target = report.scope(scopes.target()).orElseThrow();
    assertThat(target.chainBrokenFrom()).as("a cadeia reescrita é consistente").isZero();
    assertThat(target.findings()).extracting(Finding::reason).containsExactly(rewrite.reason);
    assertThat(target.firstInvalid().orElseThrow().seq()).isEqualTo(8);
    assertThat(target.statusOf(1)).isEqualTo(EventStatus.FAILED);
    ScopeResult other = report.scope(scopes.other()).orElseThrow();
    assertThat(other.passed()).isTrue();
    assertThat(other.count(EventStatus.APPROVED)).isEqualTo(8);

    // Controle negativo: sem comparar a cabeça recalculada com a folha, a reescrita passa
    VerificationReport blind = db.verifyWithoutAnchoredHeads(PRODUCTION);
    assertThat(blind.passed()).isTrue();
  }

  @Test
  void leafHashSwappedForTheRewrittenHeadFailsOnTheRoot() throws SQLException {
    TwoScopes scopes = twoAnchoredScopes();
    db.rewrite(
        PRODUCTION,
        scopes.target(),
        Rewrite.ALTER.edit().apply(db.events(PRODUCTION, scopes.target())));
    String newHead = db.events(PRODUCTION, scopes.target()).getLast().hash();
    db.attack(c ->
        exec(
            c,
            "UPDATE public.audit_checkpoint_leaf SET head_hash = ? WHERE scope_id = ?",
            newHead,
            scopes.target().id()));

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(reasonsOf(report, 1)).containsExactly(Reason.ROOT_MISMATCH);
    assertThat(findingsOf(report, scopes.target())).contains(Reason.INCLUSION_PROOF_INVALID);
  }

  @Test
  void checkpointRebuiltWithTheOriginalStampFailsOnTheStampDigest() throws SQLException {
    TwoScopes scopes = twoAnchoredScopes();
    Checkpoint original = db.checkpoints(PRODUCTION).getFirst();
    db.rewrite(
        PRODUCTION,
        scopes.target(),
        Rewrite.ALTER.edit().apply(db.events(PRODUCTION, scopes.target())));
    db.forgeCheckpoints(PRODUCTION, 1, id -> original.createdAt(), id -> original.createdAt());
    db.attack(c ->
        exec(
            c,
            "UPDATE public.audit_checkpoint SET tsa_token = ?, tsa_gen_time = ? WHERE id = 1",
            original.tsaToken(),
            java.sql.Timestamp.from(original.tsaGenTime())));

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(reasonsOf(report, 1)).containsExactly(Reason.STAMP_DIGEST_MISMATCH);
    assertThat(report.scope(scopes.other()).orElseThrow().statusOf(1))
        .isEqualTo(EventStatus.FAILED);
  }

  @Test
  void deletedMiddleCheckpointFailsByTheMissingId() throws SQLException {
    AuditScope scope = db.envelope(tenant);
    for (int i = 0; i < 3; i++) {
      db.appendMany(tenant, scope, 2);
      db.checkpoint(PRODUCTION);
      db.clock.advance(Duration.ofMinutes(30));
    }
    assertPasses(PRODUCTION);
    db.attack(c -> {
      VerifyDatabase.deleteCheckpoint(c, PRODUCTION, 2);
      return null;
    });

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(reasonsOf(report, 2)).containsExactly(Reason.CHECKPOINT_MISSING);
    assertThat(report.passed()).isFalse();
  }

  // Encadeamento e folhas, no banco

  @Test
  void previousCheckpointAlteredAfterTheNextWasStampedBreaksTheNext() throws SQLException {
    AuditScope scope = db.envelope(tenant);
    db.appendMany(tenant, scope, 2);
    db.checkpoint(PRODUCTION);
    db.clock.advance(Duration.ofMinutes(30));
    db.appendMany(tenant, scope, 2);
    db.checkpoint(PRODUCTION);
    assertPasses(PRODUCTION);
    // Só o 1 é refeito, coerente consigo mesmo: outro instante, hash recalculado e carimbo novo
    Checkpoint first = db.checkpoints(PRODUCTION).getFirst();
    Instant moved = first.createdAt().plusSeconds(1);
    CheckpointHeader header =
        new CheckpointHeader(PRODUCTION, 1, moved, first.leafCount(), first.merkleRoot(), null);
    byte[] token = db.stamps.stamp(header.hash(), moved);
    db.attack(c ->
        exec(
            c,
            "UPDATE public.audit_checkpoint SET created_at = ?, checkpoint_hash = ?,"
                + " tsa_token = ?, tsa_gen_time = ? WHERE environment = 'production' AND id = 1",
            java.sql.Timestamp.from(moved),
            header.hash(),
            token,
            java.sql.Timestamp.from(TestStamps.genTimeOf(token))));

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(reasonsOf(report, 1)).isEmpty();
    assertThat(reasonsOf(report, 2)).containsExactly(Reason.PREV_CHECKPOINT_MISMATCH);
  }

  @Test
  void alteredPreviousCheckpointHashFailsTheChain() throws SQLException {
    AuditScope scope = db.envelope(tenant);
    db.appendMany(tenant, scope, 2);
    db.checkpoint(PRODUCTION);
    db.clock.advance(Duration.ofMinutes(30));
    db.appendMany(tenant, scope, 2);
    db.checkpoint(PRODUCTION);
    assertPasses(PRODUCTION);
    db.attack(c ->
        exec(
            c,
            "UPDATE public.audit_checkpoint SET prev_checkpoint_hash = repeat('ab', 32)"
                + " WHERE environment = 'production' AND id = 2"));

    assertThat(reasonsOf(db.verify(PRODUCTION), 2)).contains(Reason.PREV_CHECKPOINT_MISMATCH);
  }

  @Test
  void leafRowDeletedFailsOnTheCount() throws SQLException {
    TwoScopes scopes = twoAnchoredScopes();
    db.attack(c ->
        exec(
            c, "DELETE FROM public.audit_checkpoint_leaf WHERE scope_id = ?", scopes.other().id()));

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(reasonsOf(report, 1)).containsExactly(Reason.LEAF_SET_INVALID);
    assertThat(report.scope(scopes.target()).orElseThrow().statusOf(8))
        .isEqualTo(EventStatus.FAILED);
  }

  // União dos escopos

  @Test
  void scopeDeletedEntirelyFailsEvenWhenTheCallerAsksOnlyForTheRemainingScopes()
      throws SQLException {
    TwoScopes scopes = twoAnchoredScopes();
    ScopeSelection remaining = ScopeSelection.of(List.of(scopes.other()));
    assertThat(db.verify(PRODUCTION, VerifierOptions.defaults(), remaining).passed()).isTrue();

    db.attack(c -> {
      exec(c, "DELETE FROM public.audit_event WHERE scope_id = ?", scopes.target().id());
      exec(c, "DELETE FROM public.audit_chain WHERE scope_id = ?", scopes.target().id());
      return null;
    });

    VerificationReport report = db.verify(PRODUCTION, VerifierOptions.defaults(), remaining);
    assertThat(report.passed()).isFalse();
    assertThat(findingsOf(report, scopes.target())).containsExactly(Reason.ANCHORED_EVENT_MISSING);
    assertThat(report.scope(scopes.other()).orElseThrow().passed()).isTrue();
  }

  // Âncora por ambiente

  private record BothEnvironments(AuditScope production, AuditScope sandbox) {}

  private static BothEnvironments bothEnvironments() throws SQLException {
    AuditScope production = db.envelope(tenant);
    AuditScope sandbox = db.envelope(sandboxTenant);
    db.appendMany(tenant, production, 3);
    db.appendMany(sandboxTenant, sandbox, 3);
    db.checkpoint(PRODUCTION);
    db.checkpoint(SANDBOX);
    db.clock.advance(Duration.ofMinutes(30));
    db.appendMany(tenant, production, 1);
    db.appendMany(sandboxTenant, sandbox, 1);
    db.checkpoint(PRODUCTION);
    db.checkpoint(SANDBOX);
    assertPasses(PRODUCTION);
    assertPasses(SANDBOX);
    return new BothEnvironments(production, sandbox);
  }

  @Test
  void leafOfOneEnvironmentInsideACheckpointOfTheOtherFails() throws SQLException {
    BothEnvironments scopes = bothEnvironments();
    List<AnchorLeaf> sandboxHeads = db.advancedHeads(SANDBOX);
    assertThat(sandboxHeads).isEmpty();
    Event sandboxHead = db.events(SANDBOX, scopes.sandbox()).getLast();
    Event productionHead = db.events(PRODUCTION, scopes.production()).getLast();
    db.clock.advance(Duration.ofMinutes(5));
    db.checkpoint(
        PRODUCTION,
        List.of(new AnchorLeaf(scopes.sandbox(), sandboxHead.seq(), sandboxHead.hash())));
    db.checkpoint(
        SANDBOX,
        List.of(new AnchorLeaf(scopes.production(), productionHead.seq(), productionHead.hash())));

    for (String environment : List.of(PRODUCTION, SANDBOX)) {
      VerificationReport report = db.verify(environment);
      AuditScope foreign = environment.equals(PRODUCTION) ? scopes.sandbox() : scopes.production();
      assertThat(report.checkpointFindings()).isEmpty();
      assertThat(report.passed()).isFalse();
      assertThat(findingsOf(report, foreign)).containsExactly(Reason.LEAF_FROM_OTHER_ENVIRONMENT);
    }
  }

  /**
   * A linha do checkpoint 2 do sandbox, com o ambiente trocado para produção, no lugar do
   * checkpoint 2 de produção: o {@code checkpoint_hash} recalculado com o ambiente não confere com
   * o gravado nem com o resumo do carimbo.
   */
  @Test
  void sandboxCheckpointRowWithTheEnvironmentSwappedFailsOnTheHashAndTheStamp()
      throws SQLException {
    bothEnvironments();
    db.attack(c -> {
      VerifyDatabase.deleteCheckpoint(c, PRODUCTION, 2);
      exec(
          c,
          "INSERT INTO public.audit_checkpoint SELECT 'production', id, created_at, leaf_count,"
              + " merkle_root, prev_checkpoint_hash, checkpoint_hash, tsa_token, tsa_gen_time,"
              + " worm_key, worm_version_id FROM public.audit_checkpoint"
              + " WHERE environment = 'sandbox' AND id = 2");
      exec(
          c,
          "INSERT INTO public.audit_checkpoint_leaf SELECT 'production', checkpoint_id,"
              + " leaf_index, scope_type, scope_id, seq, head_hash, proof"
              + " FROM public.audit_checkpoint_leaf WHERE environment = 'sandbox'"
              + " AND checkpoint_id = 2");
      return null;
    });

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(reasonsOf(report, 2))
        .contains(Reason.CHECKPOINT_HASH_MISMATCH, Reason.STAMP_DIGEST_MISMATCH);
    assertThat(report.passed()).isFalse();
    assertPasses(SANDBOX);
  }

  @Test
  void verificationOfOneEnvironmentDoesNotReadTheCheckpointsOfTheOther() throws SQLException {
    bothEnvironments();
    db.attack(c ->
        exec(
            c,
            "UPDATE public.audit_checkpoint SET tsa_token = '\\x00'::bytea,"
                + " merkle_root = repeat('0', 64) WHERE environment = 'sandbox'"));

    assertPasses(PRODUCTION);
    assertThat(db.verify(SANDBOX).passed()).isFalse();
  }

  // Instantâneo da leitura

  /**
   * Um checkpoint gravado depois da leitura dos checkpoints e antes da leitura das folhas do
   * escopo: com o instantâneo do {@code REPEATABLE READ}, a folha nova não aparece e a trilha
   * íntegra passa. Em {@code READ COMMITTED}, a conexão é recusada.
   */
  @Test
  void checkpointWrittenDuringTheVerificationIsNotSeenAndTheIntactTrailPasses()
      throws SQLException {
    AuditScope scope = db.envelope(tenant);
    db.appendMany(tenant, scope, 4);
    db.checkpoint(PRODUCTION);
    db.clock.advance(Duration.ofMinutes(30));
    db.appendMany(tenant, scope, 1);
    assertPasses(PRODUCTION);
    java.util.concurrent.atomic.AtomicBoolean fired =
        new java.util.concurrent.atomic.AtomicBoolean();

    VerificationReport report =
        db.readOnly(connection -> {
          TrailSource racing =
              new DelegatingSource(
                  JdbcTrailSource.readOnly(connection, VerifierOptions.defaults())) {
                @Override
                public List<TrailSource.Leaf> scopeLeaves(
                    String environment,
                    AuditScope target,
                    TrailSource.@org.jspecify.annotations.Nullable Leaf after,
                    int limit) {
                  if (fired.compareAndSet(false, true)) {
                    try {
                      db.checkpoint(PRODUCTION);
                    } catch (SQLException e) {
                      throw new IllegalStateException(e);
                    }
                  }
                  return super.scopeLeaves(environment, target, after, limit);
                }
              };
          return new AuditVerifier(racing, VerifierOptions.defaults(), db.clock)
              .verify(PRODUCTION, ScopeSelection.all());
        });

    assertThat(fired).isTrue();
    assertThat(report.passed()).isTrue();
    assertThat(report.totals().checkpoints()).isEqualTo(1);
    assertThat(db.checkpoints(PRODUCTION)).hasSize(2);
    assertPasses(PRODUCTION);
    assertThatThrownBy(() ->
            db.readOnly(
                Connection.TRANSACTION_READ_COMMITTED,
                connection -> AuditVerifier.over(connection, VerifierOptions.defaults(), db.clock)))
        .isInstanceOf(AuditVerificationException.class)
        .hasMessage("audit verification failed: CONNECTION_WITHOUT_SNAPSHOT");
  }

  // genTime, lacuna e evento retroativo

  /**
   * Cinco checkpoints com 1 h entre um e outro: o 1 e o 3 com eventos, o 2, o 4 e o 5 de batimento.
   * O escopo devolvido tem o evento coberto só pelo 3.
   */
  private static AuditScope fiveCheckpoints() throws SQLException {
    AuditScope first = db.envelope(tenant);
    AuditScope third = db.envelope(tenant);
    db.appendMany(tenant, first, 2);
    db.checkpoint(PRODUCTION);
    db.clock.advance(Duration.ofHours(1));
    db.checkpoint(PRODUCTION, List.of());
    db.clock.advance(Duration.ofMinutes(30));
    db.appendMany(tenant, third, 2);
    db.clock.advance(Duration.ofMinutes(30));
    db.checkpoint(PRODUCTION);
    for (int i = 0; i < 2; i++) {
      db.clock.advance(Duration.ofHours(1));
      db.checkpoint(PRODUCTION, List.of());
    }
    return third;
  }

  @Test
  void intactChainWithHeartbeatsHasNoGapAndPasses() throws SQLException {
    fiveCheckpoints();

    VerificationReport report = assertPasses(PRODUCTION);

    assertThat(report.totals().checkpoints()).isEqualTo(5);
    assertThat(report.gaps()).isEmpty();
    List<Checkpoint> rows = db.checkpoints(PRODUCTION);
    for (int i = 1; i < rows.size(); i++) {
      assertThat(Duration.between(rows.get(i - 1).tsaGenTime(), rows.get(i).tsaGenTime()))
          .isEqualTo(Duration.ofHours(1));
    }
  }

  @Test
  void lastCheckpointRedoneTenMinutesBeforeThePreviousGenTimeFailsOutOfOrder() throws SQLException {
    fiveCheckpoints();
    Instant fourth = db.checkpoints(PRODUCTION).get(3).tsaGenTime();
    Instant forged = fourth.minus(Duration.ofMinutes(10));
    db.forgeCheckpoints(PRODUCTION, 5, id -> forged, id -> forged);

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(reasonsOf(report, 5)).containsExactly(Reason.GEN_TIME_OUT_OF_ORDER);
  }

  /**
   * O checkpoint do meio trocado e os seguintes carimbados de novo, com o evento coberto alterado:
   * passa no modo só com o banco, com a lacuna entre o 2 e o 3 e o intervalo no relatório. Quem
   * reprova é o modo com a WORM.
   */
  @Test
  void middleCheckpointReplacedAndTheFollowingRestampedPassesWithAGap() throws SQLException {
    AuditScope covered = fiveCheckpoints();
    db.rewrite(PRODUCTION, covered, alterAt(covered, 0));
    Instant now = db.checkpoints(PRODUCTION).getLast().tsaGenTime().plus(Duration.ofMinutes(10));
    db.forgeCheckpoints(
        PRODUCTION,
        3,
        id -> now.plus(Duration.ofHours(id - 3)),
        id -> now.plus(Duration.ofHours(id - 3)));

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(report.passed()).isTrue();
    Instant second = db.checkpoints(PRODUCTION).get(1).tsaGenTime();
    assertThat(report.gaps()).containsExactly(new AnchorGap(2, 3, Duration.between(second, now)));
    assertThat(report.notCovered()).contains(VerificationReport.Limitation.RESTAMPED_CHECKPOINT);
  }

  @Test
  void stampsFourMinutesLateFailWithAThreeMinuteToleranceAndPassWithTheDefault()
      throws SQLException {
    fiveCheckpoints();
    List<Checkpoint> rows = db.checkpoints(PRODUCTION);
    db.forgeCheckpoints(
        PRODUCTION,
        3,
        id -> rows.get((int) id - 1).createdAt(),
        id -> rows.get((int) id - 1).createdAt().plus(Duration.ofMinutes(4)));

    VerificationReport strict =
        db.verify(
            PRODUCTION,
            VerifierOptions.defaults().withMaxStampDelay(Duration.ofMinutes(3)),
            ScopeSelection.all());
    for (long id = 3; id <= 5; id++) {
      assertThat(reasonsOf(strict, id)).containsExactly(Reason.STAMP_TIME_MISMATCH);
    }
    assertThat(db.verify(PRODUCTION).passed()).isTrue();
  }

  /**
   * A variante de 4 minutos do ataque: carimbo novo da mesma TSA 4 minutos depois, instante
   * mantido, com o evento coberto alterado. Cabe na tolerância, não deixa lacuna, e o relatório diz
   * que este modo não cobre o checkpoint carimbado de novo.
   */
  @Test
  void fourMinuteRestampFitsTheToleranceLeavesNoGapAndIsDeclaredNotCovered() throws SQLException {
    AuditScope covered = fiveCheckpoints();
    List<Checkpoint> rows = db.checkpoints(PRODUCTION);
    db.rewrite(PRODUCTION, covered, alterAt(covered, 0));
    db.forgeCheckpoints(
        PRODUCTION,
        3,
        id -> rows.get((int) id - 1).createdAt(),
        id -> rows.get((int) id - 1).createdAt().plus(Duration.ofMinutes(4)));

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(report.passed()).isTrue();
    assertThat(report.gaps()).isEmpty();
    assertThat(report.notCovered()).contains(VerificationReport.Limitation.RESTAMPED_CHECKPOINT);
    assertThat(report.stampSignatureChecked()).isFalse();
  }

  @Test
  void eventDatedLongBeforeItsFirstCheckpointIsARetroactiveSignalOutsideAGap() throws SQLException {
    AuditScope early = db.envelope(tenant);
    db.appendMany(tenant, early, 1);
    db.checkpoint(PRODUCTION);
    Instant first = db.clock.instant();
    AuditScope retro = db.envelope(tenant);
    AuditScope recent = db.envelope(tenant);
    db.clock.set(first.minus(Duration.ofHours(2)));
    db.appendMany(tenant, retro, 1);
    db.clock.set(first.plus(Duration.ofMinutes(30)));
    db.appendMany(tenant, recent, 1);
    db.clock.set(first.plus(Duration.ofMinutes(59)));
    db.checkpoint(PRODUCTION);

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(report.passed()).isTrue();
    assertThat(report.retroactiveEvents())
        .singleElement()
        .satisfies(event -> {
          assertThat(event.scope()).isEqualTo(retro);
          assertThat(event.checkpointId()).isEqualTo(2);
        });
  }

  @Test
  void eventDatedInsideAGapIsNotARetroactiveSignal() throws SQLException {
    AuditScope early = db.envelope(tenant);
    db.appendMany(tenant, early, 1);
    db.checkpoint(PRODUCTION);
    db.clock.advance(Duration.ofMinutes(20));
    db.appendMany(tenant, db.envelope(tenant), 1);
    db.clock.advance(Duration.ofHours(3));
    db.checkpoint(PRODUCTION);

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(report.gaps()).hasSize(1);
    assertThat(report.retroactiveEvents()).isEmpty();
  }

  // Limites do modo só com o banco: os dois ataques passam

  /**
   * Evento alterado, checkpoint refeito e carimbado de novo, com o instante trocado pelo {@code
   * genTime} novo, três dias depois: passa neste modo, com a lacuna como sinal.
   */
  @Test
  void restampedCheckpointThreeDaysLaterPassesInThisMode() throws SQLException {
    AuditScope scope = db.envelope(tenant);
    db.appendMany(tenant, scope, 4);
    db.checkpoint(PRODUCTION);
    db.clock.advance(Duration.ofMinutes(30));
    db.appendMany(tenant, scope, 2);
    db.checkpoint(PRODUCTION);
    assertPasses(PRODUCTION);
    db.rewrite(PRODUCTION, scope, alterFifth(scope));
    Instant later = db.clock.instant().plus(Duration.ofDays(3));
    db.forgeCheckpoints(PRODUCTION, 2, id -> later, id -> later);

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(report.passed()).isTrue();
    assertThat(report.gaps()).hasSize(1);
    assertThat(report.notCovered())
        .containsExactly(
            VerificationReport.Limitation.RESTAMPED_CHECKPOINT,
            VerificationReport.Limitation.DELETED_LAST_CHECKPOINTS,
            VerificationReport.Limitation.STAMP_FROM_ANOTHER_KEY);
  }

  /**
   * Evento alterado, cadeia reescrita e todos os checkpoints refeitos com o carimbo de uma TSA com
   * outra chave, mantidos o {@code created_at} e o {@code genTime}: passa neste modo, sem lacuna,
   * porque a assinatura do carimbo não é validada. É o controle (c) do {@code notCovered}, com
   * {@code STAMP_FROM_ANOTHER_KEY}; a validação contra o TrustStore e a WORM o reprovam.
   */
  @Test
  void checkpointsRedoneWithAStampFromAnotherKeyPassInThisMode() throws SQLException {
    AuditScope scope = db.envelope(tenant);
    db.appendMany(tenant, scope, 4);
    db.checkpoint(PRODUCTION);
    db.clock.advance(Duration.ofMinutes(30));
    db.appendMany(tenant, scope, 2);
    db.checkpoint(PRODUCTION);
    assertPasses(PRODUCTION);
    List<Checkpoint> rows = db.checkpoints(PRODUCTION);
    db.rewrite(PRODUCTION, scope, alterAt(scope, 2));
    db.forgeCheckpoints(
        PRODUCTION,
        1,
        id -> rows.get((int) id - 1).createdAt(),
        id -> rows.get((int) id - 1).createdAt(),
        TestStamps.foreign());

    VerificationReport report = db.verify(PRODUCTION);

    List<Checkpoint> forged = db.checkpoints(PRODUCTION);
    assertThat(forged.getFirst().tsaToken()).isNotEqualTo(rows.getFirst().tsaToken());
    assertThat(forged.getFirst().tsaGenTime()).isEqualTo(rows.getFirst().tsaGenTime());
    assertThat(report.passed()).isTrue();
    assertThat(report.gaps()).isEmpty();
    assertThat(report.scope(scope).orElseThrow().count(EventStatus.APPROVED)).isEqualTo(6);
    assertThat(report.stampSignatureChecked()).isFalse();
    assertThat(report.notCovered()).contains(VerificationReport.Limitation.STAMP_FROM_ANOTHER_KEY);
    assertThat(report.toJson()).doesNotContain("stamp_not_covered");
  }

  /** Último checkpoint apagado com um evento coberto alterado: os eventos 5 e 6 saem sem âncora. */
  @Test
  void deletedLastCheckpointPassesInThisModeWithItsEventsUnanchored() throws SQLException {
    AuditScope scope = db.envelope(tenant);
    db.appendMany(tenant, scope, 4);
    db.checkpoint(PRODUCTION);
    db.clock.advance(Duration.ofMinutes(30));
    db.appendMany(tenant, scope, 2);
    db.checkpoint(PRODUCTION);
    assertPasses(PRODUCTION);
    db.rewrite(PRODUCTION, scope, alterFifth(scope));
    db.attack(c -> {
      VerifyDatabase.deleteCheckpoint(c, PRODUCTION, 2);
      return null;
    });

    VerificationReport report = db.verify(PRODUCTION);

    assertThat(report.passed()).isTrue();
    ScopeResult result = report.scope(scope).orElseThrow();
    assertThat(result.statusOf(4)).isEqualTo(EventStatus.APPROVED);
    assertThat(result.statusOf(5)).isEqualTo(EventStatus.UNANCHORED);
    assertThat(result.statusOf(6)).isEqualTo(EventStatus.UNANCHORED);
    assertThat(report.notCovered())
        .contains(VerificationReport.Limitation.DELETED_LAST_CHECKPOINTS);
  }

  private static List<Event> alterFifth(AuditScope scope) throws SQLException {
    return alterAt(scope, 4);
  }

  /** Os eventos do escopo com o de índice dado alterado, para a reescrita consistente. */
  private static List<Event> alterAt(AuditScope scope, int index) throws SQLException {
    List<Event> events = new ArrayList<>(db.events(PRODUCTION, scope));
    events.set(index, MemoryAnchor.withPayload(events.get(index), "{\"n\": 55}"));
    return events;
  }
}
