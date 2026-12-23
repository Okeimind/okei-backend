package io.github.okeimind.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.api.paging.TestCursorKeys;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

/**
 * Regras do {@link HmacKeys} sem contexto: a lista fechada de propriedades, a recusa de propriedade
 * fora dela, a recusa fora do modo local em qualquer perfil e a comparação das chaves configuradas.
 * As chaves nascem por código a cada execução.
 */
class HmacKeysTest {

  @Test
  void propertiesAreExactlyTheCursorAndTheBucketKeys() {
    assertThat(HmacKeys.PROPERTIES)
        .containsExactly("okei.api.paging.cursor-key", "okei.api.rate-limit.bucket-key");
  }

  @Test
  void propertyOutsideTheListIsRefusedEvenWhenConfigured() {
    String value = TestCursorKeys.generated();
    MockEnvironment environment =
        outsideTheLocalMode("api").withProperty("okei.api.other-key", value);

    assertThatThrownBy(() -> HmacKeys.resolve(environment, "okei.api.other-key"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Refusing to start: okei.api.other-key is not one of the HMAC key properties")
        .message()
        .doesNotContain(value);
  }

  @Test
  void propertyOutsideTheListIsRefusedInTheLocalModeToo() {
    MockEnvironment local = new MockEnvironment().withProperty("okei.environment", "test");
    local.setActiveProfiles("test");

    assertThatThrownBy(() -> HmacKeys.resolve(local, "okei.api.other-key"))
        .hasMessageContaining("is not one of the HMAC key properties");
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal", "validator", ""})
  void missingKeyOutsideTheLocalModeIsRefusedInAnyProfile(String profile) {
    MockEnvironment environment = outsideTheLocalMode(profile);

    for (String property : HmacKeys.PROPERTIES) {
      assertThatThrownBy(() -> HmacKeys.resolve(environment, property))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Refusing to start: "
                  + property
                  + " is required outside the local mode, with at least 32 bytes");
    }
  }

  @Test
  void configuredKeyIsReturnedAsUtf8Bytes() {
    String value = TestCursorKeys.generated();
    MockEnvironment environment =
        outsideTheLocalMode("api").withProperty(HmacKeys.BUCKET_KEY, value);

    assertThat(HmacKeys.resolve(environment, HmacKeys.BUCKET_KEY))
        .isEqualTo(value.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void bucketKeyOfThirtyOneBytesIsRefusedWithoutTheValue() {
    String value = TestCursorKeys.generated().substring(0, 31);
    MockEnvironment environment =
        outsideTheLocalMode("api").withProperty(HmacKeys.BUCKET_KEY, value);

    assertThatThrownBy(() -> HmacKeys.resolve(environment, HmacKeys.BUCKET_KEY))
        .hasMessage("Refusing to start: okei.api.rate-limit.bucket-key must have at least 32 bytes")
        .message()
        .doesNotContain(value);
  }

  @Test
  void cursorAndBucketWithTheSameKeyAreRefusedNamingBothWithoutTheValue() {
    String value = TestCursorKeys.generated();
    MockEnvironment environment =
        outsideTheLocalMode("api")
            .withProperty(HmacKeys.CURSOR_KEY, value)
            .withProperty(HmacKeys.BUCKET_KEY, value);

    for (String property : HmacKeys.PROPERTIES) {
      assertThatThrownBy(() -> HmacKeys.resolve(environment, property))
          .hasMessage(
              "Refusing to start: okei.api.paging.cursor-key and okei.api.rate-limit.bucket-key"
                  + " must be different keys")
          .message()
          .doesNotContain(value);
    }
  }

  @Test
  void localModeGeneratesIndependentKeys() {
    MockEnvironment local = new MockEnvironment().withProperty("okei.environment", "local");
    local.setActiveProfiles("local", "api");

    byte[] cursor = HmacKeys.resolve(local, HmacKeys.CURSOR_KEY);
    byte[] bucket = HmacKeys.resolve(local, HmacKeys.BUCKET_KEY);

    assertThat(cursor).hasSize(HmacKeys.MIN_BYTES);
    assertThat(bucket).hasSize(HmacKeys.MIN_BYTES).isNotEqualTo(cursor);
  }

  private static MockEnvironment outsideTheLocalMode(String profile) {
    MockEnvironment environment =
        new MockEnvironment().withProperty("okei.environment", "production");
    environment.setActiveProfiles(profile.isEmpty() ? new String[0] : new String[] {profile});
    return environment;
  }
}
