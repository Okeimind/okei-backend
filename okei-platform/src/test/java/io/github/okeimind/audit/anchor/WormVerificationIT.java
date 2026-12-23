package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static io.github.okeimind.audit.anchor.AnchorRig.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.audit.verify.CheckpointFinding;
import io.github.okeimind.audit.verify.Finding;
import io.github.okeimind.audit.verify.Reason;
import io.github.okeimind.audit.verify.ScopeResult;
import io.github.okeimind.audit.verify.TestStamps;
import io.github.okeimind.audit.verify.TrailSource.Event;
import io.github.okeimind.audit.verify.VerificationReport;
import io.github.okeimind.audit.verify.VerificationReport.Limitation;
import io.github.okeimind.audit.verify.VerificationReport.Mode;
import io.github.okeimind.audit.verify.VerifyDatabase;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Verificação completa por ambiente: parte da listagem de {@code checkpoints/{ambiente}/}, exige
 * igualdade nos dois sentidos com o banco, compara cada linha com a versão mais antiga, reprova a
 * segunda versão e confere o carimbo guardado contra as âncoras do ambiente. O atacante é o
 * administrador do banco, que nunca chama a WORM; a segunda versão e o objeto refeito na WORM são
 * gravados pelo duplo, que representa quem controla o provedor.
 *
 * <p>Base de cada teste: três checkpoints com eventos e um de batimento em {@code production},
 * gravados pelo job real sobre o duplo, e um checkpoint em {@code sandbox}. Cada ataque tem o
 * controle que passa (o modo só com o banco, quando ele não pega) e o controle negativo (a mesma
 * verificação com o controle desligado passa).
 */
@Testcontainers
class WormVerificationIT {

  @Container
  private static final PostgreSQLContainer POSTGRES =
      io.github.okeimind.db.MigratedPostgres.newContainer();

  private static AnchorRig rig;

  private VersionAppendingWorm worm;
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
  void threeCheckpointsWithEventsAndAHeartbeat() throws SQLException {
    rig.reset();
    worm = new VersionAppendingWorm();
    rig.worm = worm;
    rig.compliance = new WormCompliance(Duration.ofDays(3650), false);
    a = rig.envelopeWithEvents(PRODUCTION, 3);
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(1);
    rig.append(a, 2);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(2);
    b = rig.envelopeWithEvents(PRODUCTION, 2);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(3);
    rig.db.clock.advance(Duration.ofHours(1));
    Checkpointer.Round heartbeat = rig.checkpointer().run(PRODUCTION);
    assertThat(heartbeat.written().id()).isEqualTo(4);
    assertThat(heartbeat.written().header().leafCount()).isZero();
    rig.envelopeWithEvents(SANDBOX, 2);
    assertThat(rig.checkpointer().run(SANDBOX).written().id()).isEqualTo(1);
  }

  // Controle: trilha intacta

  @Test
  void intactTrailPassesInBothModes() throws SQLException {
    VerificationReport full = rig.verifyWithWorm(PRODUCTION);
    VerificationReport databaseOnly = rig.db.verify(PRODUCTION);

    assertThat(full.passed()).isTrue();
    assertThat(full.mode()).isEqualTo(Mode.WITH_WORM);
    assertThat(full.checkpointFindings()).isEmpty();
    assertThat(full.totals().checkpoints()).isEqualTo(4);
    assertThat(databaseOnly.passed()).isTrue();
    assertThat(rig.verifyWithWorm(SANDBOX).passed()).isTrue();
  }

  /** O relatório da verificação completa não traz o que o modo só com o banco não cobre. */
  @Test
  void theFullReportHasNoNotCoveredAndTheDatabaseOnlyReportKeepsIt() throws SQLException {
    VerificationReport full = rig.verifyWithWorm(PRODUCTION);
    VerificationReport databaseOnly = rig.db.verify(PRODUCTION);

    assertThat(full.notCovered()).isEmpty();
    assertThat(full.stampSignatureChecked()).isTrue();
    assertThat(full.toJson()).doesNotContain("not_covered").contains("\"mode\":\"WITH_WORM\"");
    assertThat(databaseOnly.notCovered())
        .containsExactly(
            Limitation.RESTAMPED_CHECKPOINT,
            Limitation.DELETED_LAST_CHECKPOINTS,
            Limitation.STAMP_FROM_ANOTHER_KEY);
    assertThat(databaseOnly.toJson())
        .contains(
            "\"not_covered\":[\"RESTAMPED_CHECKPOINT\",\"DELETED_LAST_CHECKPOINTS\","
                + "\"STAMP_FROM_ANOTHER_KEY\"]");
  }

  // Igualdade nos dois sentidos

  /**
   * Linha do último apagada: reprova com {@code CHECKPOINT_MISSING_IN_DATABASE} no id, e o modo só
   * com o banco passa. Apagada também a do 2, reprova nos dois ids.
   */
  @Test
  void lastRowDeletedAndThenTheSecondFailWithMissingInDatabase() throws SQLException {
    rig.deleteCheckpoint(PRODUCTION, 4);

    assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
    VerificationReport last = rig.verifyWithWorm(PRODUCTION);
    assertThat(last.passed()).isFalse();
    assertThat(reasons(last)).isEqualTo(Map.of(4L, List.of(Reason.CHECKPOINT_MISSING_IN_DATABASE)));
    assertThat(rig.verifyWithWorm(PRODUCTION, controls(Control.WORM_IN_DATABASE)).passed())
        .as("sem o sentido WORM contida no banco, o último apagado passa")
        .isTrue();
    assertThat(rig.verifyWithWorm(PRODUCTION, controls(Control.COMPARE)).passed())
        .as("sem a comparação com a WORM, o último apagado passa")
        .isTrue();

    rig.deleteCheckpoint(PRODUCTION, 2);
    VerificationReport both = rig.verifyWithWorm(PRODUCTION);
    assertThat(reasons(both).get(2L))
        .containsExactly(Reason.CHECKPOINT_MISSING, Reason.CHECKPOINT_MISSING_IN_DATABASE);
    assertThat(reasons(both).get(4L)).containsExactly(Reason.CHECKPOINT_MISSING_IN_DATABASE);
  }

  /**
   * WORM vazia para o ambiente, como um bucket trocado ou uma listagem vazia do adaptador, com as
   * linhas no banco: {@code CHECKPOINT_MISSING_IN_WORM} em cada id.
   */
  @Test
  void emptyWormWithTheRowsInTheDatabaseFailsWithMissingInWormOnEveryId() throws SQLException {
    rig.worm = new VersionAppendingWorm();

    VerificationReport report = rig.verifyWithWorm(PRODUCTION);

    Map<Long, List<Reason>> expected = new LinkedHashMap<>();
    for (long id = 1; id <= 4; id++) {
      expected.put(id, List.of(Reason.CHECKPOINT_MISSING_IN_WORM));
    }
    assertThat(report.passed()).isFalse();
    assertThat(reasons(report)).isEqualTo(expected);
  }

  /** Linha gravada sem a WORM: {@code CHECKPOINT_MISSING_IN_WORM}. */
  @Test
  void rowWrittenWithoutTheWormFailsWithMissingInWorm() throws SQLException {
    SwitchableWorm dropping = new SwitchableWorm(worm);
    dropping.dropWrites = true;
    rig.worm = dropping;
    rig.append(b, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(5);
    rig.worm = worm;
    assertThat(worm.versions(CheckpointWorm.key(PRODUCTION, 5))).isEmpty();

    VerificationReport report = rig.verifyWithWorm(PRODUCTION);

    assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
    assertThat(reasons(report)).isEqualTo(Map.of(5L, List.of(Reason.CHECKPOINT_MISSING_IN_WORM)));
    assertThat(rig.verifyWithWorm(PRODUCTION, controls(Control.DATABASE_IN_WORM)).passed())
        .as("sem o sentido banco contido na WORM, a linha sem objeto passa")
        .isTrue();
  }

  /** Chave fora de sequência gravada sem passar pelo job: {@code WORM_KEY_MISSING}. */
  @Test
  void keyOutOfSequenceWrittenOutsideTheJobFailsWithKeyMissing() throws SQLException {
    worm.putIfAbsent(CheckpointWorm.key(PRODUCTION, 6), rig.wormObject(PRODUCTION, 4));

    VerificationReport report = rig.verifyWithWorm(PRODUCTION);

    assertThat(reasons(report))
        .isEqualTo(
            Map.of(
                5L,
                List.of(Reason.WORM_KEY_MISSING),
                6L,
                List.of(Reason.CHECKPOINT_MISSING_IN_DATABASE)));
    assertThat(reasons(rig.verifyWithWorm(PRODUCTION, controls(Control.CONTIGUOUS_KEYS))))
        .as("sem a contiguidade, o id que falta na WORM some do relatório")
        .doesNotContainKey(5L);
  }

  /** Segunda versão numa chave, com a linha igual à primeira: {@code WORM_EXTRA_VERSION}. */
  @Test
  void secondVersionOfAKeyWithTheRowEqualToTheFirstFailsWithExtraVersion() throws SQLException {
    worm.appendVersion(CheckpointWorm.key(PRODUCTION, 2), new byte[] {'{', '}'});

    VerificationReport report = rig.verifyWithWorm(PRODUCTION);

    assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
    assertThat(reasons(report)).isEqualTo(Map.of(2L, List.of(Reason.WORM_EXTRA_VERSION)));
    assertThat(rig.verifyWithWorm(PRODUCTION, controls(Control.EXTRA_VERSION)).passed())
        .as("com a segunda versão aceita, passa")
        .isTrue();
  }

  /**
   * Cadeia reescrita, checkpoints refeitos e carimbados de novo na mesma TSA, cada objeto refeito
   * como segunda versão da chave e a linha apontando para ela: reprova com {@code
   * WORM_EXTRA_VERSION} e {@code CHECKPOINT_DIFFERS_FROM_WORM}; o modo só com o banco passa.
   */
  @Test
  void chainRewrittenAndCheckpointsRestampedAsSecondVersionsFail() throws SQLException {
    List<StoredCheckpoint> original = rows(PRODUCTION, 4);
    rewriteLastEvent(a);
    rig.db.forgeCheckpoints(
        PRODUCTION,
        1,
        id -> original.get((int) id - 1).header().createdAt(),
        id -> original.get((int) id - 1).header().createdAt().plus(Duration.ofMinutes(4)),
        TestStamps.of(AnchorTestPki.get().production));
    for (long id = 1; id <= 4; id++) {
      StoredCheckpoint forged = rig.row(PRODUCTION, id).orElseThrow();
      String version =
          worm.appendVersion(CheckpointWorm.key(PRODUCTION, id), CheckpointObject.encode(forged));
      pointRowTo(id, version);
    }

    VerificationReport report = rig.verifyWithWorm(PRODUCTION);

    assertThat(rig.db.verify(PRODUCTION).passed())
        .as("a reescrita consistente com carimbo novo passa no modo só com o banco")
        .isTrue();
    Map<Long, List<Reason>> expected = new LinkedHashMap<>();
    for (long id = 1; id <= 4; id++) {
      expected.put(id, List.of(Reason.WORM_EXTRA_VERSION, Reason.CHECKPOINT_DIFFERS_FROM_WORM));
    }
    assertThat(reasons(report)).isEqualTo(expected);
    assertThat(reasons(rig.verifyWithWorm(PRODUCTION, controls(Control.OLDEST_VERSION))))
        .as("comparando a linha com a versão mais nova, a diferença some")
        .allSatisfy((id, found) -> assertThat(found).containsExactly(Reason.WORM_EXTRA_VERSION));
  }

  /** Os dois limites da conferência do job depois de regravar reprovam aqui também. */
  @Nested
  class AfterTheJobRestoresTheLast {

    @Test
    void eventOfALeafAlteredWithoutTheHashFails() throws SQLException {
      rig.deleteCheckpoint(PRODUCTION, 4);
      long seq = rig.db.events(PRODUCTION, b).getLast().seq();
      rig.db.attack(admin ->
          VerifyDatabase.exec(
              admin,
              "UPDATE public.audit_event SET payload = '{\"n\":999}'::jsonb WHERE environment = ?"
                  + " AND scope_id = ? AND seq = ?",
              PRODUCTION,
              b.id(),
              seq));
      Checkpointer.Round round = rig.checkpointer().run(PRODUCTION);
      assertThat(round.restored()).isNotNull();
      assertThat(round.outcome()).isNotEqualTo(Outcome.HALTED);

      VerificationReport report = rig.verifyWithWorm(PRODUCTION);

      assertThat(report.passed()).isFalse();
      assertThat(report.checkpointFindings()).isEmpty();
      assertThat(scopeReasons(report, b)).contains(Reason.HASH_MISMATCH);
    }

    @Test
    void otherScopeRewrittenConsistentlyFails() throws SQLException {
      rig.deleteCheckpoint(PRODUCTION, 4);
      rewriteLastEvent(a);
      Checkpointer.Round round = rig.checkpointer().run(PRODUCTION);
      assertThat(round.restored()).isNotNull();

      VerificationReport report = rig.verifyWithWorm(PRODUCTION);

      assertThat(report.passed()).isFalse();
      assertThat(scopeReasons(report, a)).contains(Reason.ANCHORED_HEAD_MISMATCH);
    }
  }

  // Carimbo guardado contra as âncoras do ambiente

  /**
   * O carimbo da TSA de teste ({@code sandbox}) num checkpoint de {@code production} reprova; os de
   * {@code sandbox} passam na verificação de {@code sandbox} (controle).
   */
  @Test
  void sandboxStampInAProductionCheckpointFailsAndSandboxPasses() throws SQLException {
    restampInPlace(2, TestStamps.of(AnchorTestPki.get().sandbox));

    assertThat(reasons(rig.verifyWithWorm(PRODUCTION)))
        .isEqualTo(Map.of(2L, List.of(Reason.STAMP_UNTRUSTED_TSA)));
    assertThat(rig.verifyWithWorm(SANDBOX).passed()).isTrue();
    assertThat(rig.verifyWithWorm(SANDBOX, controls(Control.OWN_ENVIRONMENT_STAMP)).passed())
        .as("conferido contra as âncoras do outro ambiente, o carimbo certo de sandbox reprova")
        .isFalse();
    assertThat(
            reasons(rig.verifyWithWorm(PRODUCTION, controls(Control.OWN_ENVIRONMENT_STAMP)))
                .get(2L))
        .as("e o de sandbox em production passa")
        .isNull();
  }

  /** (a) Isca em que só o carimbo muda: chave de uma AC de fora, {@code STAMP_UNTRUSTED_TSA}. */
  @Test
  void stampFromAnotherKeyIsTheOnlyFinding() throws SQLException {
    restampInPlace(2, TestStamps.foreign());

    VerificationReport full = rig.verifyWithWorm(PRODUCTION);
    VerificationReport databaseOnly = rig.db.verify(PRODUCTION);

    assertThat(databaseOnly.passed()).isTrue();
    assertThat(full.checkpointFindings())
        .containsExactly(new CheckpointFinding(2, List.of(Reason.STAMP_UNTRUSTED_TSA)));
    assertThat(full.toJson())
        .startsWith(
            "{\"checkpoint_findings\":[{\"id\":2,\"reasons\":[\"STAMP_UNTRUSTED_TSA\"]}],"
                + "\"complete\":true,\"environment\":\"production\",\"mode\":\"WITH_WORM\","
                + "\"parameters\":{\"clock_skew\":\"PT1S\",\"gap_limit\":\"PT1H15M\","
                + "\"gen_time_resolution\":\"PT1S\",\"max_stamp_delay\":\"PT5M\"},"
                + "\"passed\":false,\"scopes\":[")
        .contains("\"signals\":[],\"stamp_signature_checked\":true,\"totals\":{");
    assertThat(databaseOnly.toJson())
        .startsWith(
            "{\"checkpoint_findings\":[],\"complete\":true,\"environment\":\"production\","
                + "\"mode\":\"DATABASE_ONLY\",\"not_covered\":[\"RESTAMPED_CHECKPOINT\","
                + "\"DELETED_LAST_CHECKPOINTS\",\"STAMP_FROM_ANOTHER_KEY\"],"
                + "\"parameters\":{\"clock_skew\":\"PT1S\",\"gap_limit\":\"PT1H15M\","
                + "\"gen_time_resolution\":\"PT1S\",\"max_stamp_delay\":\"PT5M\"},"
                + "\"passed\":true,\"scopes\":[")
        .contains("\"signals\":[],\"stamp_signature_checked\":false,\"totals\":{");
    assertThat(rig.verifyWithWorm(PRODUCTION, controls(Control.STAMP)).passed())
        .as("sem a conferência da assinatura e da cadeia, a isca passa")
        .isTrue();
  }

  /**
   * (b) Evento alterado, cadeia reescrita de forma consistente e checkpoints refeitos com o carimbo
   * de uma TSA de outra AC, com o {@code created_at} e o {@code genTime} originais, e a WORM
   * gravada igual pelo duplo: reprova em cada checkpoint refeito; o modo só com o banco passa e
   * declara o limite.
   */
  @Test
  void checkpointsRedoneWithAnotherKeyAndTheWormWrittenEqualFailOnEachOne() throws SQLException {
    List<StoredCheckpoint> original = rows(PRODUCTION, 4);
    rewriteLastEvent(a);
    rig.db.forgeCheckpoints(
        PRODUCTION,
        1,
        id -> original.get((int) id - 1).header().createdAt(),
        id -> original.get((int) id - 1).tsaGenTime(),
        TestStamps.foreign());
    VersionAppendingWorm rewritten = new VersionAppendingWorm();
    for (long id = 1; id <= 4; id++) {
      pointRowTo(id, "1");
      rewritten.putIfAbsent(
          CheckpointWorm.key(PRODUCTION, id),
          CheckpointObject.encode(rig.row(PRODUCTION, id).orElseThrow()));
    }
    copyKeys(worm, rewritten, SANDBOX);
    rig.worm = rewritten;
    for (long id = 1; id <= 4; id++) {
      assertThat(rig.row(PRODUCTION, id).orElseThrow().tsaGenTime())
          .isEqualTo(original.get((int) id - 1).tsaGenTime());
    }

    VerificationReport full = rig.verifyWithWorm(PRODUCTION);
    VerificationReport databaseOnly = rig.db.verify(PRODUCTION);

    assertThat(databaseOnly.passed()).isTrue();
    assertThat(databaseOnly.notCovered()).contains(Limitation.STAMP_FROM_ANOTHER_KEY);
    Map<Long, List<Reason>> expected = new LinkedHashMap<>();
    for (long id = 1; id <= 4; id++) {
      expected.put(id, List.of(Reason.STAMP_UNTRUSTED_TSA));
    }
    assertThat(reasons(full)).isEqualTo(expected);
    assertThat(full.notCovered()).doesNotContain(Limitation.STAMP_FROM_ANOTHER_KEY);
  }

  /** (c) Caso negativo: o mesmo procedimento da isca, com a TSA do ambiente, passa sem motivo. */
  @Test
  void restampedByTheEnvironmentTsaAtTheSameGenTimePasses() throws SQLException {
    byte[] before = rig.row(PRODUCTION, 2).orElseThrow().tsaToken();
    restampInPlace(2, TestStamps.of(AnchorTestPki.get().production));
    assertThat(rig.row(PRODUCTION, 2).orElseThrow().tsaToken()).isNotEqualTo(before);

    VerificationReport full = rig.verifyWithWorm(PRODUCTION);

    assertThat(full.passed()).isTrue();
    assertThat(full.checkpointFindings()).isEmpty();
  }

  /**
   * Caminhos de falha da verificação completa no log: nenhuma linha traz o carimbo, a chave da
   * WORM, o {@code checkpoint_hash}, o id de escopo nem o hash da folha, nem os da linha nem os do
   * objeto refeito.
   */
  @Test
  void failurePathsLeaveNoTokenScopeOrWormKeyInTheLog() throws SQLException {
    List<StoredCheckpoint> original = rows(PRODUCTION, 4);
    worm.putIfAbsent(CheckpointWorm.key(PRODUCTION, 6), rig.wormObject(PRODUCTION, 4));
    worm.appendVersion(CheckpointWorm.key(PRODUCTION, 2), new byte[] {'{', '}'});
    rig.deleteCheckpoint(PRODUCTION, 4);
    restampInPlace(1, TestStamps.foreign());
    rig.compliance = new WormCompliance(Duration.ofDays(3650), false);
    worm.retentionOfEveryVersion(
        new io.github.okeimind.shared.WormRetention(
            io.github.okeimind.shared.WormLockMode.GOVERNANCE, VersionAppendingWorm.RETAIN_UNTIL));

    List<String> lines;
    VerificationReport report;
    try (io.github.okeimind.ops.CapturedLogs captured =
        io.github.okeimind.ops.CapturedLogs.start()) {
      report = rig.verifyWithWorm(PRODUCTION);
      lines = captured.lines();
    }

    assertThat(report.passed()).isFalse();
    assertThat(lines).anyMatch(line -> line.contains("anchor worm verify finished"));
    List<String> forbidden = new ArrayList<>();
    for (StoredCheckpoint row : original) {
      forbidden.add(java.util.Base64.getEncoder().encodeToString(row.tsaToken()).substring(0, 40));
      forbidden.add(row.wormKey());
      forbidden.add(row.checkpointHash());
      row.leaves()
          .forEach(leaf -> {
            forbidden.add(leaf.leaf().scope().id().toString());
            forbidden.add(leaf.leaf().headHash());
          });
    }
    forbidden.add(
        java.util.Base64.getEncoder()
            .encodeToString(rig.row(PRODUCTION, 1).orElseThrow().tsaToken())
            .substring(0, 40));
    for (String line : lines) {
      for (String value : forbidden) {
        assertThat(line).doesNotContain(value);
      }
    }
  }

  // Apoio

  /** Controles que cada teste desliga, um por vez. */
  private enum Control {
    COMPARE,
    DATABASE_IN_WORM,
    WORM_IN_DATABASE,
    OLDEST_VERSION,
    EXTRA_VERSION,
    CONTIGUOUS_KEYS,
    STAMP,
    OWN_ENVIRONMENT_STAMP
  }

  private static WormVerifier.Controls controls(Control off) {
    return new WormVerifier.Controls(
        off != Control.COMPARE,
        off != Control.DATABASE_IN_WORM,
        off != Control.WORM_IN_DATABASE,
        off != Control.OLDEST_VERSION,
        off != Control.EXTRA_VERSION,
        off != Control.CONTIGUOUS_KEYS,
        off != Control.STAMP,
        true,
        off != Control.OWN_ENVIRONMENT_STAMP);
  }

  private static Map<Long, List<Reason>> reasons(VerificationReport report) {
    Map<Long, List<Reason>> found = new LinkedHashMap<>();
    for (CheckpointFinding finding : report.checkpointFindings()) {
      found.put(finding.checkpointId(), finding.reasons());
    }
    return found;
  }

  private static Set<Reason> scopeReasons(VerificationReport report, AuditScope scope) {
    return report.scopes().stream()
        .filter(result -> result.scope().equals(scope))
        .map(ScopeResult::findings)
        .flatMap(List::stream)
        .map(Finding::reason)
        .collect(Collectors.toSet());
  }

  private static List<StoredCheckpoint> rows(String environment, int count) throws SQLException {
    List<StoredCheckpoint> rows = new ArrayList<>();
    for (long id = 1; id <= count; id++) {
      rows.add(rig.row(environment, id).orElseThrow());
    }
    return rows;
  }

  /** A linha passa a apontar a chave do id e a versão dada, como o atacante faz. */
  private static void pointRowTo(long id, String version) throws SQLException {
    rig.db.attack(admin ->
        VerifyDatabase.exec(
            admin,
            "UPDATE public.audit_checkpoint SET worm_key = ?, worm_version_id = ?"
                + " WHERE environment = ? AND id = ?",
            CheckpointWorm.key(PRODUCTION, id),
            version,
            PRODUCTION,
            id));
  }

  /**
   * Troca só o carimbo do checkpoint, com o mesmo {@code checkpoint_hash}, {@code created_at} e
   * {@code genTime}, na linha e no objeto, que o duplo grava como primeira e única versão.
   */
  private void restampInPlace(long id, TestStamps with) throws SQLException {
    StoredCheckpoint row = rig.row(PRODUCTION, id).orElseThrow();
    byte[] token = with.stamp(row.checkpointHash(), row.tsaGenTime());
    assertThat(TestStamps.genTimeOf(token)).isEqualTo(row.tsaGenTime());
    rig.db.attack(admin ->
        VerifyDatabase.exec(
            admin,
            "UPDATE public.audit_checkpoint SET tsa_token = ? WHERE environment = ? AND id = ?",
            token,
            PRODUCTION,
            id));
    StoredCheckpoint changed = rig.row(PRODUCTION, id).orElseThrow();
    VersionAppendingWorm replaced = new VersionAppendingWorm();
    for (String key : worm.list("")) {
      List<String> versions = worm.versions(key);
      byte[] first =
          key.equals(CheckpointWorm.key(PRODUCTION, id))
              ? CheckpointObject.encode(changed)
              : worm.read(key, versions.getFirst()).orElseThrow();
      replaced.putIfAbsent(key, first);
      for (String version : versions.subList(1, versions.size())) {
        replaced.appendVersion(key, worm.read(key, version).orElseThrow());
      }
    }
    worm = replaced;
    rig.worm = replaced;
    assertThat(replaced.versions(CheckpointWorm.key(PRODUCTION, id))).containsExactly("1");
  }

  private static void copyKeys(VersionAppendingWorm from, VersionAppendingWorm to, String env) {
    for (String key : from.list(CheckpointWorm.prefix(env))) {
      to.putIfAbsent(key, from.read(key, "1").orElseThrow());
    }
  }

  private static void rewriteLastEvent(AuditScope scope) throws SQLException {
    List<Event> events = new ArrayList<>(rig.db.events(PRODUCTION, scope));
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
    rig.db.rewrite(PRODUCTION, scope, events);
  }
}
