package io.github.okeimind.files.adapters.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class S3StoragePropertiesTest {

  @Test
  void requiresTheCredentials() {
    assertThatThrownBy(() -> new S3StorageProperties(" ", "secret", true, Duration.ofMinutes(1)))
        .hasMessageContaining("access-key");
    assertThatThrownBy(() -> new S3StorageProperties("access", "", true, Duration.ofMinutes(1)))
        .hasMessageContaining("secret-key");
  }

  @Test
  void presignedPutTtlStaysWithinTheSignatureLimit() {
    assertThat(new S3StorageProperties("access", "secret", true, Duration.ofSeconds(1)))
        .isNotNull();
    assertThat(new S3StorageProperties("access", "secret", true, Duration.ofDays(7))).isNotNull();
    assertThatThrownBy(
            () -> new S3StorageProperties("access", "secret", true, Duration.ofMillis(999)))
        .hasMessageContaining("presigned-put-ttl");
    assertThatThrownBy(() ->
            new S3StorageProperties("access", "secret", true, Duration.ofDays(7).plusSeconds(1)))
        .hasMessageContaining("presigned-put-ttl");
  }

  @Test
  void toStringHidesTheSecret() {
    String secret = "s3-secret-for-test";

    assertThat(new S3StorageProperties("access", secret, true, Duration.ofMinutes(1)).toString())
        .doesNotContain(secret)
        .contains("access");
  }
}
