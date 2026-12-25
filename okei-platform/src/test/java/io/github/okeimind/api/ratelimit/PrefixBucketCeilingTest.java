package io.github.okeimind.api.ratelimit;

import static io.github.okeimind.api.ratelimit.MemoryLimiters.block;
import static io.github.okeimind.api.ratelimit.MemoryLimiters.network;
import static io.github.okeimind.api.ratelimit.MemoryLimiters.perMinute;
import static io.github.okeimind.api.ratelimit.MemoryLimiters.property;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.internal.ratelimit.LocalBuckets;
import io.github.okeimind.api.ratelimit.BucketClass.WhenFull;
import java.net.InetAddress;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * O teto do mapa de blocos: um bloco ocupa um lugar, qualquer que seja o número de redes dele; no
 * teto, o bloco novo não entra, e decide o balde da rede ou, sem linha para ela, o destino da
 * classe; o bloco que o tempo encheu de novo sai e abre lugar. O valor fora do limite recusa a
 * subida sem aparecer na mensagem.
 */
class PrefixBucketCeilingTest {

  private static final int CEILING = 50;

  @Test
  void networksOfABlockTakeOnePlace() {
    try (TestLimiters limiters = new TestLimiters()) {
      PrefixBuckets buckets = buckets(limiters, new PerMinutePolicy(480));

      for (int i = 0; i < 1_100; i++) {
        consume(buckets, network(block(0), i));
      }

      assertThat(buckets.size()).isEqualTo(1);
    }
  }

  @Test
  void theMapStopsAtTheCeilingAndRefilledBlocksLeaveIt() {
    try (TestLimiters limiters = new TestLimiters()) {
      PrefixBuckets buckets = buckets(limiters, new PerMinutePolicy(60));
      for (int i = 0; i < CEILING; i++) {
        assertThat(consume(buckets, network(block(i), 0))).isTrue();
      }
      for (int i = CEILING; i < CEILING + 1_000; i++) {
        assertThat(consume(buckets, network(block(i), 0))).as("block %d", i).isFalse();
      }
      assertThat(buckets.size()).isEqualTo(CEILING);

      // Uma ficha gasta de 60 por minuto volta em um segundo.
      limiters.clock.advance(Duration.ofMillis(999));
      assertThat(consume(buckets, network(block(CEILING), 0))).isFalse();
      limiters.clock.advance(Duration.ofMillis(1));
      assertThat(consume(buckets, network(block(CEILING), 0))).isTrue();
      assertThat(buckets.size()).isEqualTo(1);
    }
  }

  /** O teto de cada classe vem da propriedade dela, e encher uma não tira lugar de outra. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void withTheMapFullANewBlockHasTheDestinationOfTheClass(BucketClass bucketClass) {
    Map<String, String> properties = new HashMap<>();
    for (BucketClass each : MemoryLimiters.BY_ADDRESS) {
      properties.put(property(each, "max-new-buckets-per-minute.ipv6"), "1");
      properties.put(property(each, "prefix-bucket-max-keys"), "2");
    }
    properties.put(property(bucketClass, "prefix-bucket-max-keys"), "4");
    try (MemoryLimiters limiters = new MemoryLimiters(properties)) {
      // A única linha nova do minuto, que ocupa um lugar do mapa em cada classe.
      for (BucketClass each : MemoryLimiters.BY_ADDRESS) {
        limiters.consume(each, network(block(5_000), 0));
      }
      for (int i = 0; i < 3; i++) {
        assertThat(limiters.consume(bucketClass, network(block(i), 0))).isEmpty();
      }

      int perMinute = perMinute(bucketClass);
      int passed = 0;
      for (int i = 3; i < 3 + 1_000; i++) {
        passed += limiters.consume(bucketClass, network(block(i), 0)).isEmpty() ? 1 : 0;
      }

      boolean overflow = bucketClass.whenFull() == WhenFull.OVERFLOW;
      assertThat(passed).isEqualTo(overflow ? perMinute : 1_000);
      if (overflow) {
        assertThat(limiters.consume(bucketClass, network(block(3), 0)))
            .contains(Duration.ofMinutes(1).dividedBy(perMinute));
      }
      // Quem já está no mapa segue no balde do bloco.
      assertThat(limiters.consume(bucketClass, network(block(0), 1))).isEmpty();
      assertThat(limiters.decisions(bucketClass, "prefix_bucket")).isEqualTo(4);
      // O mapa das outras classes ainda tem o lugar dele.
      for (BucketClass other : MemoryLimiters.BY_ADDRESS) {
        if (other != bucketClass) {
          limiters.consume(other, network(block(0), 0));
          assertThat(limiters.decisions(other, "prefix_bucket")).as(other.name()).isEqualTo(1);
        }
      }

      limiters.clock.advance(Duration.ofMinutes(1).minusMillis(1));
      limiters.consume(bucketClass, network(block(2_000), 0));
      assertThat(limiters.decisions(bucketClass, "prefix_bucket")).isEqualTo(5);
    }
  }

  /** Sem lugar para o bloco, a rede com linha segue só no balde dela. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void withTheMapFullANetworkWithARowHasOnlyItsOwnBucket(BucketClass bucketClass) {
    int perMinute = perMinute(bucketClass);
    String known = network(block(1), 0);
    try (MemoryLimiters limiters =
        new MemoryLimiters(Map.of(property(bucketClass, "prefix-bucket-max-keys"), "1"))) {
      limiters.consume(bucketClass, known);
      limiters.clock.advance(Duration.ofSeconds(30));
      limiters.consume(bucketClass, network(block(2), 0));

      for (int i = 0; i < perMinute; i++) {
        assertThat(limiters.consume(bucketClass, known)).as("request %d", i + 1).isEmpty();
      }
      assertThat(limiters.consume(bucketClass, known))
          .contains(Duration.ofMinutes(1).dividedBy(perMinute));
      assertThat(limiters.decisions(bucketClass, "prefix_full")).isEqualTo(perMinute + 1);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "public-routes.token-and-otp",
        "public-routes.sign",
        "public-routes.validate-by-code",
        "public-routes.validate-by-file",
        "auth-failures.per-ip"
      })
  void aCeilingBelowOneRefusesTheStart(String bucketClass) {
    String property = "okei.ratelimit." + bucketClass + ".prefix-bucket-max-keys";

    assertRefused(property, "-7731", "prefix-bucket-max-keys must be at least 1", bucketClass);
    assertRefused(property, "0", "prefix-bucket-max-keys must be at least 1", bucketClass);
    started(property, "1", start -> assertThat(start).isNull());
  }

  @Test
  void aFactorOutsideTheLimitsRefusesTheStart() {
    String property = "okei.ratelimit.prefix-bucket-factor";
    String message = "okei.ratelimit.prefix-bucket-factor must be from 1 to 1000";

    assertRefused(property, "0", message, "");
    assertRefused(property, "7731", message, "");
    started(property, "1", start -> assertThat(start).isNull());
    started(property, "1000", start -> assertThat(start).isNull());
  }

  /** O produto da classe pelo fator, até uma ficha por nanossegundo, também sem estourar o long. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void aBlockFasterThanATokenPerNanosecondRefusesTheStart(BucketClass bucketClass) {
    String property = property(bucketClass, "per-minute");
    String message =
        property + " times okei.ratelimit.prefix-bucket-factor must be at most 60000000000";

    assertRefused(property, "937500001", message, "");
    assertRefused(property, "9223372036854775807", message, "");
    started(property, "937500000", start -> assertThat(start).isNull());
  }

  /** No limite do produto o balde do bloco ainda decide. */
  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void aBlockAtATokenPerNanosecondStillDecides(BucketClass bucketClass) {
    Map<String, String> properties =
        Map.of(
            property(bucketClass, "per-minute"), "937500000",
            property(bucketClass, "max-new-buckets-per-minute.ipv6"), "1");
    try (MemoryLimiters limiters = new MemoryLimiters(properties)) {
      assertThat(limiters.passed(bucketClass, block(0), 3)).isEqualTo(3);
      assertThat(limiters.decisions(bucketClass, "prefix_bucket")).isEqualTo(2);
    }
  }

  private static void assertRefused(
      String property, String value, String message, String bucketClass) {
    started(
        property,
        value,
        failure -> {
          assertThat(failure).isNotNull();
          StringBuilder messages = new StringBuilder();
          for (Throwable each = failure; each != null; each = each.getCause()) {
            messages.append(each.getMessage()).append('\n');
          }
          assertThat(messages.toString()).contains(message).contains(bucketClass);
          if (value.length() > 1) {
            assertThat(messages.toString()).doesNotContain(value);
          }
        });
  }

  private static void started(
      String property, String value, Consumer<@Nullable Throwable> failure) {
    new ApplicationContextRunner()
        .withUserConfiguration(OnlyTheProperties.class)
        .withPropertyValues(property + "=" + value)
        .run(context -> failure.accept(context.getStartupFailure()));
  }

  private static PrefixBuckets buckets(TestLimiters limiters, PerMinutePolicy policy) {
    return limiters.limiters.prefixes(limiters.keys, BucketClass.PUBLIC_SIGN, policy, CEILING);
  }

  /** Se havia lugar para o bloco no mapa; a ficha, quando há, é gasta. */
  private static boolean consume(PrefixBuckets buckets, String address) {
    LocalBuckets.Attempt attempt =
        buckets.reserve(ClientAddress.of(InetAddress.ofLiteral(address), 64), new byte[32]);
    if (attempt instanceof LocalBuckets.Held held) {
      held.spend();
    }
    return !(attempt instanceof LocalBuckets.NoPlace);
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(AddressRateLimitProperties.class)
  static class OnlyTheProperties {}
}
