package io.github.okeimind.audit.verify;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.TrailSource.Event;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * O relatório: modo, o que o modo não cobre, a situação de cada evento (aprovado, sem âncora e
 * reprovado), as contagens, o limite de tempo e o texto JSON só com ids opacos, {@code seq},
 * motivos e contagens.
 */
class VerifierReportTest {

  private static final String ENV = "production";

  @Test
  void eventsAfterTheLastCheckpointAreUnanchoredUntilTheNextCheckpoint() {
    MemoryAnchor anchor = new MemoryAnchor();
    AuditScope scope = AuditScope.envelope(UUID.randomUUID());
    anchor.appendMany(ENV, scope, 4);
    anchor.checkpoint(ENV);
    anchor.clock.advance(Duration.ofMinutes(5));
    anchor.appendMany(ENV, scope, 3);

    VerificationReport before = anchor.verify(ENV);

    assertThat(before.passed()).isTrue();
    ScopeResult result = before.scope(scope).orElseThrow();
    for (long seq = 1; seq <= 4; seq++) {
      assertThat(result.statusOf(seq)).isEqualTo(EventStatus.APPROVED);
    }
    for (long seq = 5; seq <= 7; seq++) {
      assertThat(result.statusOf(seq)).isEqualTo(EventStatus.UNANCHORED);
    }
    assertThat(result.count(EventStatus.APPROVED)).isEqualTo(4);
    assertThat(result.count(EventStatus.UNANCHORED)).isEqualTo(3);
    assertThat(before.totals().unanchoredEvents()).isEqualTo(3);

    anchor.clock.advance(Duration.ofMinutes(5));
    anchor.checkpoint(ENV);
    VerificationReport after = anchor.verify(ENV);

    assertThat(after.passed()).isTrue();
    assertThat(anchor.leafOf(ENV, 2, scope).seq()).isEqualTo(7);
    ScopeResult anchored = after.scope(scope).orElseThrow();
    for (long seq = 1; seq <= 7; seq++) {
      assertThat(anchored.statusOf(seq)).isEqualTo(EventStatus.APPROVED);
    }
    assertThat(after.totals().approvedEvents()).isEqualTo(7);
  }

  @Test
  void brokenChainFailsFromTheBreakAndAFailingLeafFailsUpToIt() {
    MemoryAnchor anchor = new MemoryAnchor();
    AuditScope scope = AuditScope.envelope(UUID.randomUUID());
    anchor.appendMany(ENV, scope, 4);
    anchor.checkpoint(ENV);
    anchor.appendMany(ENV, scope, 4);
    Event sixth = anchor.trail.events(ENV, scope).get(6L);
    anchor.trail.events(ENV, scope).put(6L, MemoryAnchor.withPayload(sixth, "{\"n\":99}"));

    ScopeResult broken = anchor.verify(ENV).scope(scope).orElseThrow();
    assertThat(broken.statusOf(4)).isEqualTo(EventStatus.APPROVED);
    assertThat(broken.statusOf(5)).isEqualTo(EventStatus.UNANCHORED);
    assertThat(broken.statusOf(6)).isEqualTo(EventStatus.FAILED);
    assertThat(broken.statusOf(8)).isEqualTo(EventStatus.FAILED);
    assertThat(broken.count(EventStatus.FAILED)).isEqualTo(3);
    assertThat(broken.count(EventStatus.APPROVED)).isEqualTo(4);
    assertThat(broken.count(EventStatus.UNANCHORED)).isEqualTo(1);

    // Folha que não confere reprova os eventos até ela, mesmo com a cadeia íntegra
    MemoryAnchor rewritten = new MemoryAnchor();
    rewritten.appendMany(ENV, scope, 4);
    rewritten.checkpoint(ENV);
    rewritten.appendMany(ENV, scope, 2);
    List<Event> edited = new ArrayList<>(rewritten.eventsOf(ENV, scope));
    edited.set(1, MemoryAnchor.withPayload(edited.get(1), "{\"n\":42}"));
    rewritten.rewrite(ENV, scope, edited);

    ScopeResult failedLeaf = rewritten.verify(ENV).scope(scope).orElseThrow();
    assertThat(failedLeaf.chainBrokenFrom()).isZero();
    assertThat(failedLeaf.anchorFailedThrough()).isEqualTo(4);
    assertThat(failedLeaf.statusOf(1)).isEqualTo(EventStatus.FAILED);
    assertThat(failedLeaf.statusOf(4)).isEqualTo(EventStatus.FAILED);
    assertThat(failedLeaf.statusOf(5)).isEqualTo(EventStatus.UNANCHORED);
  }

  @Test
  void reportDeclaresTheModeWhatItDoesNotCoverAndThatTheStampSignatureWasNotChecked() {
    MemoryAnchor anchor = new MemoryAnchor();
    anchor.appendMany(ENV, AuditScope.envelope(UUID.randomUUID()), 2);
    anchor.checkpoint(ENV);

    VerificationReport report = anchor.verify(ENV);

    assertThat(report.mode()).isEqualTo(VerificationReport.Mode.DATABASE_ONLY);
    assertThat(report.notCovered())
        .containsExactly(
            VerificationReport.Limitation.RESTAMPED_CHECKPOINT,
            VerificationReport.Limitation.DELETED_LAST_CHECKPOINTS,
            VerificationReport.Limitation.STAMP_FROM_ANOTHER_KEY);
    assertThat(report.stampSignatureChecked()).isFalse();
    assertThat(report.toJson())
        .contains("\"mode\":\"DATABASE_ONLY\"")
        .contains(
            "\"not_covered\":[\"RESTAMPED_CHECKPOINT\",\"DELETED_LAST_CHECKPOINTS\","
                + "\"STAMP_FROM_ANOTHER_KEY\"]")
        .doesNotContain("stamp_not_covered")
        .contains("\"stamp_signature_checked\":false")
        .contains("\"max_stamp_delay\":\"PT5M\"")
        .contains("\"gap_limit\":\"PT1H15M\"");
  }

  /**
   * Canários no payload, no tipo de evento e no ator, e o tenant de cada evento: nada disso aparece
   * no relatório, nem com a cadeia íntegra nem nos caminhos de falha.
   */
  @Test
  void reportCarriesOnlyOpaqueIdsSeqReasonsAndCounts() {
    MemoryAnchor anchor = new MemoryAnchor();
    String canary = "canario-" + UUID.randomUUID();
    AuditScope scope = AuditScope.envelope(UUID.randomUUID());
    anchor.append(ENV, scope, Map.of("email", canary + "@example.com", "name", canary));
    anchor.append(ENV, scope, Map.of("phone", "+55 71 99999-0000", "note", canary));
    anchor.checkpoint(ENV);
    anchor.appendMany(ENV, scope, 1);
    String intact = anchor.verify(ENV).toJson();
    Event first = anchor.trail.events(ENV, scope).get(1L);
    anchor
        .trail
        .events(ENV, scope)
        .put(1L, MemoryAnchor.withPayload(first, "{\"email\":\"" + canary + "-x\"}"));
    VerificationReport failed = anchor.verify(ENV);

    assertThat(failed.passed()).isFalse();
    for (String text : List.of(intact, failed.toJson(), failed.toString())) {
      assertThat(text)
          .doesNotContain(canary)
          .doesNotContain("99999")
          .doesNotContain(anchor.organization.toString())
          .doesNotContain(anchor.account.toString())
          .doesNotContain("op-1")
          .doesNotContain("envelope.viewed")
          .contains(scope.id().toString());
    }
  }

  @Test
  void bigChainReadInPagesGivesTheSameReportAsOnePage() {
    MemoryAnchor anchor = new MemoryAnchor();
    AuditScope scope = AuditScope.envelope(UUID.randomUUID());
    anchor.appendMany(ENV, scope, 20_000);
    anchor.checkpoint(ENV);
    anchor.appendMany(ENV, scope, 3);

    InMemoryTrail trail = anchor.trail;
    VerificationReport paged =
        new AuditVerifier(trail, VerifierOptions.defaults().withPageSize(500), anchor.clock)
            .verify(ENV, ScopeSelection.all());
    int pagedQueries = trail.calls("events");
    int largest = trail.largestPage;
    trail.calls.clear();
    VerificationReport whole =
        new AuditVerifier(trail, VerifierOptions.defaults().withPageSize(50_000), anchor.clock)
            .verify(ENV, ScopeSelection.all());

    assertThat(paged.toJson()).isEqualTo(whole.toJson());
    assertThat(paged).usingRecursiveComparison().ignoringFields("parameters").isEqualTo(whole);
    assertThat(pagedQueries).isEqualTo(20_003 / 500 + 1);
    assertThat(trail.calls("events")).isEqualTo(1);
    assertThat(largest).isEqualTo(500);
    assertThat(paged.totals().approvedEvents()).isEqualTo(20_000);
    assertThat(paged.totals().unanchoredEvents()).isEqualTo(3);
  }

  @Test
  void timeLimitLeavesTheReportIncompleteAndNotPassed() {
    MemoryAnchor anchor = new MemoryAnchor();
    for (int i = 0; i < 5; i++) {
      anchor.appendMany(ENV, AuditScope.envelope(UUID.randomUUID()), 3);
    }
    anchor.checkpoint(ENV);
    ChainVerifierTest.TickingSource ticking = new ChainVerifierTest.TickingSource(anchor);

    VerificationReport report =
        new AuditVerifier(
                ticking,
                VerifierOptions.defaults().withTimeLimit(Duration.ofMinutes(2)),
                anchor.clock)
            .verify(ENV, ScopeSelection.all());

    assertThat(report.complete()).isFalse();
    assertThat(report.passed()).isFalse();
    assertThat(report.totals().scopes()).isLessThan(5);
    assertThat(report.toJson()).contains("\"complete\":false");
  }

  @Test
  void listsStopAtTheCeilingAndTheTotalsKeepCounting() {
    MemoryAnchor anchor = new MemoryAnchor();
    for (int i = 0; i < 4; i++) {
      AuditScope scope = AuditScope.envelope(UUID.randomUUID());
      anchor.appendMany(ENV, scope, 2);
      anchor.trail.heads(ENV).put(scope, new TrailSource.Head(2, "ab".repeat(32)));
    }
    VerifierOptions defaults = VerifierOptions.defaults();
    VerifierOptions small =
        new VerifierOptions(
            defaults.maxStampDelay(),
            defaults.gapLimit(),
            defaults.genTimeResolution(),
            defaults.clockSkew(),
            defaults.pageSize(),
            defaults.timeLimit(),
            defaults.queryTimeout(),
            2);

    VerificationReport report = anchor.verifier(small).verify(ENV, ScopeSelection.all());

    assertThat(report.scopes()).hasSize(2);
    assertThat(report.totals().scopes()).isEqualTo(4);
    assertThat(report.totals().failedScopes()).isEqualTo(4);
  }
}
