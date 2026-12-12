package io.github.okeimind.files.adapters.s3;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.StorageEnvironment;
import io.github.okeimind.files.internal.StorageLocation;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;

class S3PutPresignerTest {

  private static final AwsCredentialsIdentity CREDENTIALS =
      AwsCredentialsIdentity.create("test-access-key", "test-secret-key");
  private static final Duration TTL = Duration.ofMinutes(15);
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-03-02T12:00:00.750Z"), ZoneOffset.UTC);

  private static StorageLocation route(String endpoint) {
    return new StorageLocation(
        UUID.randomUUID(),
        "local",
        URI.create(endpoint),
        "us-east-1",
        "okei-production-documents",
        StorageEnvironment.PRODUCTION,
        DataClass.DOCUMENTS);
  }

  @Test
  void signsWithTheInjectedClockAndTheConfiguredTtl() {
    S3PutPresigner presigner = new S3PutPresigner(CREDENTIALS, true, TTL, CLOCK);

    S3PutPresigner.Signed signed =
        presigner.presignPut(route("http://storage.test:8333"), "a/b.pdf");

    Map<String, String> query = query(signed.url());
    assertThat(query)
        .containsEntry("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
        .containsEntry("X-Amz-Date", "20260302T120000Z")
        .containsEntry("X-Amz-Expires", "900")
        .containsEntry("X-Amz-SignedHeaders", "host")
        .containsEntry(
            "X-Amz-Credential", "test-access-key%2F20260302%2Fus-east-1%2Fs3%2Faws4_request")
        .containsKey("X-Amz-Signature");
    assertThat(signed.expiresAt()).isEqualTo(Instant.parse("2026-03-02T12:15:00Z"));
  }

  @Test
  void pathStyleKeepsTheBucketInThePath() {
    S3PutPresigner presigner = new S3PutPresigner(CREDENTIALS, true, TTL, CLOCK);

    URI url = presigner.presignPut(route("http://storage.test:8333"), "a/b.pdf").url();

    assertThat(url.getScheme()).isEqualTo("http");
    assertThat(url.getHost()).isEqualTo("storage.test");
    assertThat(url.getPort()).isEqualTo(8333);
    assertThat(url.getRawPath()).isEqualTo("/okei-production-documents/a/b.pdf");
  }

  @Test
  void virtualHostStylePutsTheBucketInTheHost() {
    S3PutPresigner presigner = new S3PutPresigner(CREDENTIALS, false, TTL, CLOCK);

    URI url = presigner.presignPut(route("https://storage.test"), "a/b.pdf").url();

    assertThat(url.getHost()).isEqualTo("okei-production-documents.storage.test");
    assertThat(url.getPort()).isEqualTo(-1);
    assertThat(url.getRawPath()).isEqualTo("/a/b.pdf");
  }

  @Test
  void keepsTheBasePathOfTheEndpoint() {
    S3PutPresigner presigner = new S3PutPresigner(CREDENTIALS, true, TTL, CLOCK);

    URI url = presigner.presignPut(route("https://storage.test/s3/"), "a/b.pdf").url();

    assertThat(url.getRawPath()).isEqualTo("/s3/okei-production-documents/a/b.pdf");
  }

  @Test
  void aLaterClockGivesAnotherSignature() {
    S3PutPresigner first = new S3PutPresigner(CREDENTIALS, true, TTL, CLOCK);
    S3PutPresigner later =
        new S3PutPresigner(CREDENTIALS, true, TTL, Clock.offset(CLOCK, Duration.ofSeconds(1)));
    StorageLocation route = route("http://storage.test:8333");

    assertThat(query(first.presignPut(route, "a/b.pdf").url()).get("X-Amz-Signature"))
        .isNotEqualTo(query(later.presignPut(route, "a/b.pdf").url()).get("X-Amz-Signature"));
  }

  private static Map<String, String> query(URI url) {
    return Arrays.stream(url.getRawQuery().split("&"))
        .map(pair -> pair.split("=", 2))
        .collect(Collectors.toMap(pair -> pair[0], pair -> pair[1]));
  }
}
