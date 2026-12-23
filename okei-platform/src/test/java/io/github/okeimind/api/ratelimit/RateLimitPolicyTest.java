package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.tenancy.TenantScope;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Política do limite: o padrão de 600 por minuto com rajada de 100, o piso de 60 por minuto na
 * construção e o resolvedor que troca valor inválido da fonte pelo padrão e conta a troca, sem
 * rótulo.
 */
class RateLimitPolicyTest {

  private static final RequestActor ACTOR =
      new RequestActor(
          UUID.randomUUID(),
          TenantScope.account("production", UUID.randomUUID(), UUID.randomUUID()),
          null,
          Set.of("envelopes:read"));

  @Test
  void defaultIsSixHundredPerMinuteWithABurstOfOneHundred() {
    assertThat(RateLimitPolicy.DEFAULT.perMinute()).isEqualTo(600);
    assertThat(RateLimitPolicy.DEFAULT.burst()).isEqualTo(100);
    assertThat(RateLimitPolicy.FLOOR_PER_MINUTE).isEqualTo(60);
    assertThat(RateLimitPolicy.DEFAULT.perToken()).isEqualTo(Duration.ofMillis(100));
    assertThat(RateLimitPolicy.DEFAULT.window()).isEqualTo(Duration.ofSeconds(10));
  }

  @ParameterizedTest
  @CsvSource({"59, 1", "10, 10", "0, 0", "-600, 100"})
  void belowTheFloorIsRefused(long perMinute, long burst) {
    assertThatThrownBy(() -> new RateLimitPolicy(perMinute, burst))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("rate limit below the floor of 60 per minute");
  }

  @ParameterizedTest
  @CsvSource({"600, 0", "60, -1"})
  void burstBelowOneIsRefused(long perMinute, long burst) {
    assertThatThrownBy(() -> new RateLimitPolicy(perMinute, burst))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("rate limit burst must be at least 1");
  }

  @ParameterizedTest
  @CsvSource({"600, 601", "60, 61"})
  void burstAboveTheLimitPerMinuteIsRefused(long perMinute, long burst) {
    assertThatThrownBy(() -> new RateLimitPolicy(perMinute, burst))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("rate limit burst above the limit per minute");
  }

  @Test
  void floorAndBurstEdgesAreAccepted() {
    RateLimitPolicy floor = new RateLimitPolicy(60, 60);

    assertThat(floor.perToken()).isEqualTo(Duration.ofSeconds(1));
    assertThat(floor.window()).isEqualTo(Duration.ofMinutes(1));
    assertThat(new RateLimitPolicy(60, 1).window()).isEqualTo(Duration.ofSeconds(1));
  }

  @Test
  void baitSourceBelowTheFloorFallsBackToTheDefaultAndIsCounted() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RateLimitPolicyResolver resolver =
        new RateLimitPolicyResolver(actor -> new RateLimitPolicySource.Values(10, 10), registry);

    RateLimitPolicy first = resolver.resolve(ACTOR);
    RateLimitPolicy second = resolver.resolve(ACTOR);

    assertThat(first).isEqualTo(RateLimitPolicy.DEFAULT);
    assertThat(second).isEqualTo(RateLimitPolicy.DEFAULT);
    assertThat(registry.get(RateLimitPolicyResolver.INVALID_POLICY_METRIC).counter().count())
        .isEqualTo(2);
    assertThat(registry.get(RateLimitPolicyResolver.INVALID_POLICY_METRIC).counter().getId())
        .satisfies(id -> assertThat(id.getTags()).isEmpty());
  }

  @ParameterizedTest
  @CsvSource({"59, 59", "600, 0", "600, 601", "-1, -1"})
  void resolverNeverReturnsAnInvalidPolicy(long perMinute, long burst) {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RateLimitPolicyResolver resolver =
        new RateLimitPolicyResolver(
            actor -> new RateLimitPolicySource.Values(perMinute, burst), registry);

    RateLimitPolicy policy = resolver.resolve(ACTOR);

    assertThat(policy.perMinute()).isGreaterThanOrEqualTo(RateLimitPolicy.FLOOR_PER_MINUTE);
    assertThat(policy).isEqualTo(RateLimitPolicy.DEFAULT);
    assertThat(registry.get(RateLimitPolicyResolver.INVALID_POLICY_METRIC).counter().count())
        .isEqualTo(1);
  }

  @Test
  void validValuesFromTheSourceAreUsedWithoutCounting() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RateLimitPolicyResolver resolver =
        new RateLimitPolicyResolver(actor -> new RateLimitPolicySource.Values(60, 5), registry);

    assertThat(resolver.resolve(ACTOR)).isEqualTo(new RateLimitPolicy(60, 5));
    assertThat(registry.get(RateLimitPolicyResolver.INVALID_POLICY_METRIC).counter().count())
        .isZero();
  }

  @Test
  void productionSourceDeliversTheDefault() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    assertThat(new RateLimitPolicyResolver(RateLimitPolicySource.DEFAULT, registry).resolve(ACTOR))
        .isEqualTo(RateLimitPolicy.DEFAULT);
    assertThat(registry.get(RateLimitPolicyResolver.INVALID_POLICY_METRIC).counter().count())
        .isZero();
  }
}
