package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.internal.ratelimit.StoreResult.FailureClass;
import io.github.okeimind.api.ratelimit.RateLimitSignals.DecisionResult;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Resultados das métricas do limitador, fixos aqui por literal: um resultado novo ou renomeado muda
 * os painéis e os alertas, e precisa mudar este teste e o guia.
 */
class RateLimitSignalsTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final RateLimitSignals signals = new RateLimitSignals(registry);

  @Test
  void resultsAreAClosedList() {
    assertThat(Arrays.stream(DecisionResult.values()).map(DecisionResult::label))
        .containsExactlyInAnyOrder(
            "queue_full", "table_full", "local_full", "prefix_bucket", "prefix_full");
    assertThat(Arrays.stream(FailureClass.values()).map(FailureClass::label))
        .containsExactlyInAnyOrder("contended", "unavailable", "saturated");
  }

  @ParameterizedTest
  @EnumSource
  void eachSignalCountsOnItsResultWithTheClassAndNothingElse(BucketClass bucketClass) {
    signals.queueFull(bucketClass);
    signals.tableFull(bucketClass);
    signals.localFull(bucketClass);
    signals.prefixBucket(bucketClass);
    signals.prefixFull(bucketClass);
    for (FailureClass failure : FailureClass.values()) {
      signals.storeFailure(bucketClass, failure);
    }

    assertThat(results("okei.ratelimit.decision"))
        .containsExactlyInAnyOrder(
            "queue_full", "table_full", "local_full", "prefix_bucket", "prefix_full");
    assertThat(results("okei.ratelimit.store_failure"))
        .containsExactlyInAnyOrder("contended", "unavailable", "saturated");
    assertThat(registry.getMeters())
        .hasSize(8)
        .allSatisfy(meter -> {
          assertThat(meter.getId().getTags())
              .extracting(Tag::getKey)
              .containsExactlyInAnyOrder("bucket", "result");
          assertThat(meter.getId().getTag("bucket")).isEqualTo(bucketClass.label());
        });
  }

  private List<String> results(String metric) {
    return registry.find(metric).counters().stream()
        .filter(counter -> counter.count() == 1)
        .map(counter -> String.valueOf(counter.getId().getTag("result")))
        .toList();
  }
}
