package io.github.okeimind.shared.adapters.worm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.adapters.worm.ObjectLockProbe.Report;
import io.github.okeimind.shared.adapters.worm.ObjectLockProbe.Result;
import io.github.okeimind.shared.adapters.worm.ObjectLockProbe.Target;
import io.github.okeimind.shared.adapters.worm.ObjectLockProbe.Verdict;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Configuração da sonda e o resumo do relatório dela. */
class ObjectLockProbeTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-19T10:00:00Z"), ZoneOffset.UTC);

  private static Map<String, String> configuration(SimulatedS3 server) {
    Map<String, String> values = new HashMap<>();
    values.put("okei.probe.s3.endpoint", server.endpoint().toString());
    values.put("okei.probe.s3.region", SimulatedS3.REGION);
    values.put("okei.probe.s3.bucket", "probe");
    values.put("okei.probe.s3.access-key", "probe-access");
    values.put("okei.probe.s3.secret-key", "probe-secret");
    values.put("okei.probe.s3.path-style-access", "true");
    return values;
  }

  @ParameterizedTest
  @ValueSource(strings = {"endpoint", "region", "bucket", "access-key", "secret-key"})
  void anIncompleteConfigurationIsRefusedWithoutAConnection(String missing) {
    try (SimulatedS3 server = SimulatedS3.start(CLOCK)) {
      Map<String, String> values = configuration(server);
      values.remove("okei.probe.s3." + missing);

      assertThat(Target.anyConfigured(values::get)).isTrue();
      assertThatThrownBy(() -> ObjectLockProbe.run(Target.from(values::get), "incompleta"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("okei.probe.s3." + missing)
          .hasMessageNotContaining("probe-secret");
      assertThat(server.connections()).isZero();
    }
  }

  @Test
  void aCompleteConfigurationRunsAndNoneSkips() {
    try (SimulatedS3 server = SimulatedS3.start(CLOCK)) {
      Map<String, String> values = configuration(server);

      assertThat(ObjectLockProbe.run(Target.from(values::get), "completa").results()).hasSize(9);
      assertThat(server.connections()).isPositive();
      assertThat(Target.anyConfigured(Map.<String, String>of()::get)).isFalse();
    }
  }

  private static Report report(Map<Character, Verdict> changed) {
    List<Result> results = new ArrayList<>();
    for (char item = 'a'; item <= 'i'; item++) {
      results.add(
          new Result(item, "operação", changed.getOrDefault(item, Verdict.MEETS), "Detalhe."));
    }
    return new Report("montado no teste", results);
  }

  @Test
  void everyRequiredItemInPlaceIsSaidInTheSummary() {
    String text = report(Map.of()).text();
    assertThat(text)
        .contains("Itens obrigatórios (a, b, c, f, g, i): todos em atende")
        .contains("modo de escrita: conditional");
    for (char item = 'a'; item <= 'i'; item++) {
      assertThat(text).contains("(" + item + ") operação: atende.");
    }
  }

  @ParameterizedTest
  @ValueSource(chars = {'a', 'b', 'c', 'f', 'g', 'i'})
  void aRequiredItemOutOfPlaceAppearsInTheSummary(char item) {
    assertThat(report(Map.of(item, Verdict.DIVERGES)).text())
        .contains("fora de atende: (" + item + ") diverge\n")
        .doesNotContain("todos em atende");
    assertThat(report(Map.of(item, Verdict.FAILS)).requiredOutOfPlace())
        .containsExactly("(" + item + ") não atende");
  }

  @Test
  void theSecondVersionAndTheMarkerAreNotRequired() {
    Report report = report(Map.of('e', Verdict.DIVERGES, 'h', Verdict.DIVERGES));
    assertThat(report.requiredOutOfPlace()).isEmpty();
    assertThat(report.text()).contains("(e) operação: diverge.", "todos em atende");
  }

  @Test
  void theConditionalWritePicksTheWriteMode() {
    for (Verdict verdict : List.of(Verdict.FAILS, Verdict.DIVERGES)) {
      Report report = report(Map.of('d', verdict));
      assertThat(report.text()).contains("modo de escrita: unconditional");
      assertThat(report.requiredOutOfPlace()).isEmpty();
    }
  }

  @Test
  void aRequiredItemThatDidNotRunIsOutOfPlace() {
    Report whole = report(Map.of());
    Report partial =
        new Report(
            "incompleto", whole.results().stream().filter(result -> result.item() != 'f').toList());
    assertThat(partial.requiredOutOfPlace()).containsExactly("(f) não executada");
  }
}
