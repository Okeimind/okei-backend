package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.paging.PagingConfiguration;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TestEnvironments;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

/**
 * Chave do HMAC do balde na subida do papel {@code api}, junto da paginação. Fora do modo local:
 * sem a chave, com 31 bytes ou igual à chave do cursor a aplicação não sobe, e nenhuma mensagem da
 * falha traz o valor de nenhuma das duas; com 32 bytes e diferente, sobe. No modo local, sem as
 * duas propriedades, sobe com duas chaves geradas diferentes. As chaves nascem por código a cada
 * execução.
 */
class RateLimitKeyConfigTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withUserConfiguration(PagingConfiguration.class, RateLimitConfiguration.class)
          .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
          .withBean(
              Clock.class,
              () -> new MutableClock(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC));

  @Test
  void missingBucketKeyRefusesTheStart() {
    String cursor = TestCursorKeys.generated();

    api(HmacKeys.CURSOR_KEY + "=" + cursor)
        .run(context ->
            assertRefused(
                context,
                "Refusing to start: okei.api.rate-limit.bucket-key is required outside the local"
                    + " mode, with at least 32 bytes",
                cursor));
  }

  @Test
  void bucketKeyOfThirtyOneBytesRefusesTheStart() {
    String cursor = TestCursorKeys.generated();
    String bucket = TestCursorKeys.generated().substring(0, 31);

    api(HmacKeys.CURSOR_KEY + "=" + cursor, HmacKeys.BUCKET_KEY + "=" + bucket)
        .run(context ->
            assertRefused(
                context,
                "Refusing to start: okei.api.rate-limit.bucket-key must have at least 32 bytes",
                cursor,
                bucket));
  }

  @Test
  void bucketKeyEqualToTheCursorKeyRefusesTheStart() {
    String same = TestCursorKeys.generated();

    api(HmacKeys.CURSOR_KEY + "=" + same, HmacKeys.BUCKET_KEY + "=" + same)
        .run(context ->
            assertRefused(
                context,
                "Refusing to start: okei.api.paging.cursor-key and okei.api.rate-limit.bucket-key"
                    + " must be different keys",
                same));
  }

  @Test
  void bucketKeyOfThirtyTwoBytesDifferentFromTheCursorStarts() {
    String cursor = TestCursorKeys.generated();
    String bucket = TestCursorKeys.generated().substring(0, 32);

    api(HmacKeys.CURSOR_KEY + "=" + cursor, HmacKeys.BUCKET_KEY + "=" + bucket)
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(CredentialRateLimiter.class);
          // Tempo máximo padrão de cada consulta do limitador.
          assertThat(context.getBean(RateLimitProperties.class).storeTimeout())
              .isEqualTo(Duration.ofMillis(200));
        });
  }

  @Test
  void limiterPoolWithoutIdleConnectionsRefusesTheStart() {
    String cursor = TestCursorKeys.generated();
    String bucket = TestCursorKeys.generated();

    api(
            HmacKeys.CURSOR_KEY + "=" + cursor,
            HmacKeys.BUCKET_KEY + "=" + bucket,
            "okei.api.rate-limit.pool-minimum-idle=0")
        .run(context ->
            assertRefused(
                context,
                "okei.api.rate-limit.pool-minimum-idle must be at least 1",
                cursor,
                bucket));
  }

  @Test
  void localModeWithoutBothKeysStartsWithTwoDifferentGeneratedKeys() {
    runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("local", "api"))
        .withPropertyValues(TestEnvironments.LOCAL)
        .run(context -> {
          assertThat(context).hasNotFailed();
          byte[] bucket = bucketKeyOf(context.getBean(CredentialRateLimiter.class));
          byte[] cursor = cursorKeyOf(context.getBean(PagingConfiguration.class));

          assertThat(bucket).hasSize(HmacKeys.MIN_BYTES);
          assertThat(cursor).hasSize(HmacKeys.MIN_BYTES);
          assertThat(bucket).isNotEqualTo(cursor);
        });
  }

  private ApplicationContextRunner api(String... properties) {
    return runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("api"))
        .withPropertyValues(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .withPropertyValues(properties);
  }

  private static void assertRefused(
      AssertableApplicationContext context, String message, String... values) {
    assertThat(context).hasFailed();
    Throwable failure = context.getStartupFailure();
    assertThat(failure).rootCause().hasMessage(message);
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      for (String value : values) {
        assertThat(String.valueOf(cause.getMessage())).doesNotContain(value);
      }
    }
  }

  /** A chave do HMAC que o limitador montado usa, lida só pelo teste. */
  private static byte[] bucketKeyOf(CredentialRateLimiter limiter) {
    Object keys = ReflectionTestUtils.getField(limiter, "keys");
    return ((SecretKeySpec) ReflectionTestUtils.getField(keys, "key")).getEncoded();
  }

  /** A chave do HMAC do cursor que a paginação montada usa, lida só pelo teste. */
  private static byte[] cursorKeyOf(PagingConfiguration paging) {
    Object value = ReflectionTestUtils.getField(paging, "paging");
    Object codec =
        ReflectionTestUtils.getField(
            value instanceof Optional<?> optional ? optional.orElseThrow() : value, "codec");
    return ((SecretKeySpec) ReflectionTestUtils.getField(codec, "key")).getEncoded();
  }
}
