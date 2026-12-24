package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static io.github.okeimind.audit.anchor.AnchorRig.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.audit.anchor.Checkpointer.Round;
import io.github.okeimind.audit.verify.TrailSource.Event;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Os quatro alertas da âncora são o conjunto fechado do contador {@code okei.anchor.alerts}, com os
 * rótulos {@code alert} e {@code environment} e nenhum outro; o gauge {@code okei.anchor.halted}
 * acompanha a parada por ambiente. Nos cenários da restauração, da divergência e da versão extra,
 * cada alerta sai como métrica e como log, com ambiente, id do checkpoint e motivo, sem o objeto, o
 * carimbo, os escopos nem a chave da WORM.
 */
@Testcontainers
class AnchorAlertsIT {

  @Container
  private static final PostgreSQLContainer POSTGRES =
      io.github.okeimind.db.MigratedPostgres.newContainer();

  private static AnchorRig rig;
  private AuditScope a;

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
  void reset() throws SQLException {
    rig.reset();
  }

  @Test
  void alertCounterIsTheClosedSetWithOnlyTheAlertAndEnvironmentTags() {
    List<Meter> counters = List.copyOf(rig.registry.find(AnchorMetrics.ALERTS).meters());
    assertThat(counters).hasSize(8);
    for (Meter counter : counters) {
      assertThat(counter.getId().getTags())
          .extracting(Tag::getKey)
          .containsExactlyInAnyOrder("alert", "environment");
    }
    assertThat(counters.stream().map(c -> c.getId().getTag("alert")).collect(Collectors.toSet()))
        .containsExactlyInAnyOrder(
            "anchor_gap", "anchor_divergence", "anchor_extra_version", "anchor_restored_from_worm");
    assertThat(
            counters.stream().map(c -> c.getId().getTag("environment")).collect(Collectors.toSet()))
        .containsExactlyInAnyOrder(PRODUCTION, SANDBOX);
    assertThat(rig.registry.find(AnchorMetrics.HALTED).gauges())
        .allSatisfy(gauge ->
            assertThat(gauge.getId().getTags())
                .extracting(Tag::getKey)
                .containsExactly("environment"))
        .hasSize(2);
  }

  /** Depois de gravar e conferir nos dois ambientes, os instantes só têm o rótulo do ambiente. */
  @Test
  void lastSuccessGaugesCarryOnlyTheEnvironmentTag() throws SQLException {
    for (String environment : List.of(PRODUCTION, SANDBOX)) {
      rig.envelopeWithEvents(environment, 1);
      rig.checkpointer().run(environment);
      rig.conference().run(environment);
    }

    List<Meter> meters =
        rig.registry.getMeters().stream()
            .filter(meter -> meter.getId().getName().endsWith(".last.success"))
            .toList();
    assertThat(meters)
        .extracting(meter -> meter.getId().getName() + meter.getId().getTags())
        .containsExactlyInAnyOrder(
            "okei.anchor.checkpoint.last.success[tag(environment=production)]",
            "okei.anchor.checkpoint.last.success[tag(environment=sandbox)]",
            "okei.anchor.conference.last.success[tag(environment=production)]",
            "okei.anchor.conference.last.success[tag(environment=sandbox)]");
  }

  @Test
  void restorationAndDivergenceGoToTheMetricAndTheLogWithoutObjectTokenScopeOrKey()
      throws SQLException {
    twoCheckpoints();
    StoredCheckpoint second = rig.row(PRODUCTION, 2).orElseThrow();
    rig.deleteCheckpoint(PRODUCTION, 2);
    rewriteLastEvent(a);
    rig.db.clock.advance(Duration.ofMinutes(5));

    List<String> lines;
    try (CapturedLogs captured = CapturedLogs.start()) {
      Round round = rig.checkpointer().run(PRODUCTION);
      assertThat(round.outcome()).isEqualTo(Outcome.HALTED);
      rig.db.clock.advance(Duration.ofMinutes(5));
      assertThat(rig.checkpointer().run(PRODUCTION).outcome()).isEqualTo(Outcome.HALTED);
      lines = captured.lines();
    }

    assertThat(count("anchor_restored_from_worm", PRODUCTION)).isEqualTo(1);
    assertThat(count("anchor_divergence", PRODUCTION)).isEqualTo(2);
    assertThat(count("anchor_divergence", SANDBOX)).isZero();
    assertThat(halted(PRODUCTION)).isEqualTo(1);
    assertThat(halted(SANDBOX)).isZero();
    List<String> alerts = alertLines(lines);
    assertThat(alerts)
        .anySatisfy(line ->
            assertThat(line)
                .contains(
                    "alert=anchor_restored_from_worm environment=production checkpoint_id=2"
                        + " reason=none"))
        .anySatisfy(line ->
            assertThat(line)
                .contains(
                    "alert=anchor_divergence environment=production checkpoint_id=2"
                        + " reason=restored_leaf_mismatch"));
    assertNoSensitiveValue(lines, second);
  }

  @Test
  void extraVersionGoesToTheMetricAndTheLog() throws SQLException {
    VersionAppendingWorm versioned = new VersionAppendingWorm();
    rig.worm = versioned;
    twoCheckpoints();
    versioned.appendVersion(CheckpointWorm.key(PRODUCTION, 2), new byte[] {'{', '}'});
    rig.db.clock.advance(Duration.ofMinutes(5));

    List<String> lines;
    try (CapturedLogs captured = CapturedLogs.start()) {
      assertThat(rig.checkpointer().run(PRODUCTION).outcome()).isEqualTo(Outcome.HALTED);
      lines = captured.lines();
    }

    assertThat(count("anchor_extra_version", PRODUCTION)).isEqualTo(1);
    assertThat(count("anchor_divergence", PRODUCTION)).isZero();
    assertThat(halted(PRODUCTION)).isEqualTo(1);
    assertThat(alertLines(lines))
        .singleElement()
        .satisfies(line ->
            assertThat(line)
                .contains(
                    "alert=anchor_extra_version environment=production checkpoint_id=2"
                        + " reason=extra_version"));
    assertNoSensitiveValue(lines, rig.row(PRODUCTION, 2).orElseThrow());
  }

  @Test
  void gaugeFollowsTheHaltAndTheAcknowledgement() throws SQLException {
    twoCheckpoints();
    rig.deleteCheckpoint(PRODUCTION, 2);
    rig.deleteCheckpoint(PRODUCTION, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    rig.checkpointer().run(PRODUCTION);
    rig.checkpointer().run(SANDBOX);
    assertThat(halted(PRODUCTION)).isEqualTo(1);
    assertThat(halted(SANDBOX)).isZero();
    assertThat(count("anchor_divergence", PRODUCTION)).isEqualTo(1);
  }

  /**
   * Conferência diária: lacuna, divergência com parada e versão extra saem como métrica e como log,
   * com ambiente, id do checkpoint e motivo, sem valor sensível; o gauge acompanha a parada gravada
   * pela conferência, só no ambiente dela, e depois do reconhecimento o job encontra a divergência
   * e para de novo.
   */
  @Test
  void dailyConferenceAlertsGoToTheMetricAndTheLogAndTheGaugeFollowsItsHalt() throws SQLException {
    VersionAppendingWorm versioned = new VersionAppendingWorm();
    rig.worm = versioned;
    rig.compliance = new io.github.okeimind.shared.WormCompliance(Duration.ofDays(3650), false);
    twoCheckpoints();
    rig.db.clock.advance(Duration.ofHours(2));
    rig.append(a, 1);
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(3);
    StoredCheckpoint third = rig.row(PRODUCTION, 3).orElseThrow();
    byte[] other =
        io.github.okeimind.audit.verify.TestStamps.of(AnchorTestPki.get().production)
            .stamp(third.checkpointHash(), third.tsaGenTime());
    rig.db.attack(admin ->
        io.github.okeimind.audit.verify.VerifyDatabase.exec(
            admin,
            "UPDATE public.audit_checkpoint SET tsa_token = ? WHERE environment = ? AND id = 3",
            other,
            PRODUCTION));
    versioned.appendVersion(CheckpointWorm.key(PRODUCTION, 1), new byte[] {'{', '}'});

    List<String> lines;
    try (CapturedLogs captured = CapturedLogs.start()) {
      rig.conference().run(PRODUCTION);
      rig.conference().run(SANDBOX);
      lines = captured.lines();
    }

    assertThat(count("anchor_gap", PRODUCTION)).isEqualTo(1);
    assertThat(count("anchor_divergence", PRODUCTION)).isEqualTo(1);
    assertThat(count("anchor_extra_version", PRODUCTION)).isEqualTo(1);
    assertThat(count("anchor_divergence", SANDBOX)).isZero();
    assertThat(halted(PRODUCTION)).isEqualTo(1);
    assertThat(halted(SANDBOX)).isZero();
    assertThat(alertLines(lines))
        .containsExactlyInAnyOrder(
            alertLine(
                lines,
                "alert=anchor_extra_version environment=production checkpoint_id=1"
                    + " reason=extra_version"),
            alertLine(
                lines,
                "alert=anchor_divergence environment=production checkpoint_id=3"
                    + " reason=checkpoint_differs"),
            alertLine(
                lines, "alert=anchor_gap environment=production checkpoint_id=3 reason=none"));
    assertNoSensitiveValue(lines, third);
    assertNoSensitiveValue(lines, rig.row(PRODUCTION, 3).orElseThrow());

    rig.acknowledge(PRODUCTION);
    rig.append(a, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    rig.checkpointer().run(PRODUCTION);
    assertThat(halted(PRODUCTION))
        .as("o job encontra a divergência de novo e para, com o gauge em 1")
        .isEqualTo(1);
  }

  /**
   * Divergência não corrigida em duas conferências, num dia e no seguinte: o contador sobe nas
   * duas, o gauge fica em 1 só no ambiente dela, e o {@code conferred_through} do log é o id da
   * marca, nunca o da linha falsa adiante. Nenhuma linha traz valor sensível.
   */
  @Test
  void unresolvedDivergenceIsCountedAgainAndTheLogShowsTheMark() throws SQLException {
    rig.worm = new VersionAppendingWorm();
    rig.compliance = new io.github.okeimind.shared.WormCompliance(Duration.ofDays(3650), false);
    twoCheckpoints();
    StoredCheckpoint second = rig.row(PRODUCTION, 2).orElseThrow();
    byte[] other =
        io.github.okeimind.audit.verify.TestStamps.of(AnchorTestPki.get().production)
            .stamp(second.checkpointHash(), second.tsaGenTime());
    AnchorConference conference = rig.conference();
    assertThat(conference.run(SANDBOX).alerts()).isEmpty();
    rig.db.attack(admin -> {
      io.github.okeimind.audit.verify.VerifyDatabase.exec(
          admin,
          "INSERT INTO public.audit_checkpoint (environment, id, created_at, leaf_count,"
              + " merkle_root, prev_checkpoint_hash, checkpoint_hash, tsa_token, tsa_gen_time,"
              + " worm_key, worm_version_id) SELECT environment, 1000, created_at, leaf_count,"
              + " merkle_root, prev_checkpoint_hash, checkpoint_hash, tsa_token, tsa_gen_time,"
              + " worm_key, worm_version_id FROM public.audit_checkpoint"
              + " WHERE environment = ? AND id = 2",
          PRODUCTION);
      return io.github.okeimind.audit.verify.VerifyDatabase.exec(
          admin,
          "UPDATE public.audit_checkpoint SET tsa_token = ? WHERE environment = ? AND id = 2",
          other,
          PRODUCTION);
    });

    for (int day = 1; day <= 2; day++) {
      List<String> lines;
      try (CapturedLogs captured = CapturedLogs.start()) {
        conference.run(PRODUCTION);
        conference.run(SANDBOX);
        lines = captured.lines();
      }

      assertThat(count("anchor_divergence", PRODUCTION)).isEqualTo(2 * day);
      assertThat(count("anchor_divergence", SANDBOX)).isZero();
      assertThat(halted(PRODUCTION)).isEqualTo(1);
      assertThat(halted(SANDBOX)).isZero();
      assertThat(alertLines(lines))
          .containsExactlyInAnyOrder(
              alertLine(
                  lines,
                  "alert=anchor_divergence environment=production checkpoint_id=2"
                      + " reason=checkpoint_differs"),
              alertLine(
                  lines,
                  "alert=anchor_divergence environment=production checkpoint_id=1000"
                      + " reason=database_ahead"));
      assertThat(lines)
          .filteredOn(line ->
              line.contains("anchor conference:") && line.contains("environment=production"))
          .singleElement()
          .satisfies(line -> assertThat(line).contains("conferred_through=1 alerts=2"));
      assertNoSensitiveValue(lines, second);
      assertNoSensitiveValue(lines, rig.row(PRODUCTION, 2).orElseThrow());
      rig.db.clock.advance(Duration.ofDays(1));
    }
    assertThat(rig.halts(PRODUCTION))
        .containsExactlyInAnyOrder("checkpoint_differs 2", "database_ahead 1000");
  }

  private static String alertLine(List<String> lines, String fragment) {
    return lines.stream()
        .filter(line -> line.contains("anchor alert:") && line.contains(fragment))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no alert line with " + fragment));
  }

  private void twoCheckpoints() throws SQLException {
    a = rig.envelopeWithEvents(PRODUCTION, 3);
    rig.checkpointer().run(PRODUCTION);
    rig.append(a, 2);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(2);
  }

  private static double count(String alert, String environment) {
    return rig.registry
        .get(AnchorMetrics.ALERTS)
        .tag("alert", alert)
        .tag("environment", environment)
        .counter()
        .count();
  }

  private static double halted(String environment) {
    return rig.registry.get(AnchorMetrics.HALTED).tag("environment", environment).gauge().value();
  }

  private static List<String> alertLines(List<String> lines) {
    return lines.stream().filter(line -> line.contains("anchor alert:")).toList();
  }

  /** Nenhuma linha traz o carimbo, os escopos, o id de escopo nem a chave da WORM. */
  private static void assertNoSensitiveValue(List<String> lines, StoredCheckpoint checkpoint) {
    Set<String> forbidden = new java.util.LinkedHashSet<>();
    String token = Base64.getEncoder().encodeToString(checkpoint.tsaToken());
    forbidden.add(token.substring(0, 40));
    forbidden.add(checkpoint.wormKey());
    // A máscara do log cobre os 20 dígitos do id: o prefixo denuncia a chave
    forbidden.add(CheckpointWorm.prefix(checkpoint.header().environment()));
    forbidden.add(checkpoint.checkpointHash());
    for (StoredCheckpoint.StoredLeaf leaf : checkpoint.leaves()) {
      forbidden.add(leaf.leaf().scope().id().toString());
      forbidden.add(leaf.leaf().headHash());
    }
    for (String line : lines) {
      for (String value : forbidden) {
        assertThat(line).doesNotContain(value);
      }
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
