package io.github.okeimind.files.adapters.s3;

import io.github.okeimind.files.internal.StorageLocation;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.HttpSigner;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import software.amazon.awssdk.utils.http.SdkHttpUtils;

/**
 * Gera a URL pré-assinada de PUT com o assinador SigV4 do AWS SDK v2 e o {@link Clock} da
 * aplicação. O {@code S3Presigner} do SDK lê a hora do relógio do sistema e não aceita outro
 * relógio; aqui a hora da assinatura e o vencimento saem do mesmo {@link Clock}.
 *
 * <p>A assinatura cobre só o host e deixa o corpo sem assinatura ({@code UNSIGNED-PAYLOAD}), como o
 * presigner do SDK. O SigV4 conta o prazo em segundos inteiros, a partir do {@code X-Amz-Date}.
 */
final class S3PutPresigner {

  private static final String SERVICE = "s3";

  private final AwsV4HttpSigner signer = AwsV4HttpSigner.create();
  private final AwsCredentialsIdentity credentials;
  private final boolean pathStyleAccess;
  private final Duration ttl;
  private final Clock clock;

  S3PutPresigner(
      AwsCredentialsIdentity credentials, boolean pathStyleAccess, Duration ttl, Clock clock) {
    this.credentials = credentials;
    this.pathStyleAccess = pathStyleAccess;
    this.ttl = ttl;
    this.clock = clock;
  }

  /** URL assinada e instante de vencimento. */
  record Signed(URI url, Instant expiresAt) {}

  Signed presignPut(StorageLocation route, String key) {
    Instant signedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
    SdkHttpRequest request =
        SdkHttpRequest.builder()
            .method(SdkHttpMethod.PUT)
            .uri(origin(route))
            .encodedPath(path(route, key))
            .build();
    URI url =
        signer
            .sign(sign ->
                sign.identity(credentials)
                    .request(request)
                    .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, SERVICE)
                    .putProperty(AwsV4HttpSigner.REGION_NAME, route.region())
                    .putProperty(
                        AwsV4HttpSigner.AUTH_LOCATION, AwsV4HttpSigner.AuthLocation.QUERY_STRING)
                    .putProperty(AwsV4HttpSigner.EXPIRATION_DURATION, ttl)
                    .putProperty(AwsV4HttpSigner.PAYLOAD_SIGNING_ENABLED, false)
                    .putProperty(AwsV4HttpSigner.DOUBLE_URL_ENCODE, false)
                    .putProperty(AwsV4HttpSigner.NORMALIZE_PATH, false)
                    .putProperty(HttpSigner.SIGNING_CLOCK, Clock.fixed(signedAt, ZoneOffset.UTC)))
            .request()
            .getUri();
    return new Signed(url, signedAt.plus(ttl));
  }

  private URI origin(StorageLocation route) {
    URI endpoint = route.endpoint();
    String host = pathStyleAccess ? endpoint.getHost() : route.bucket() + "." + endpoint.getHost();
    String port = endpoint.getPort() < 0 ? "" : ":" + endpoint.getPort();
    return URI.create(endpoint.getScheme() + "://" + host + port);
  }

  private String path(StorageLocation route, String key) {
    String base = route.endpoint().getRawPath() == null ? "" : route.endpoint().getRawPath();
    if (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    String encodedKey = SdkHttpUtils.urlEncodeIgnoreSlashes(key);
    return pathStyleAccess
        ? base + "/" + route.bucket() + "/" + encodedKey
        : base + "/" + encodedKey;
  }
}
