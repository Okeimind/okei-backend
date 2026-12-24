package io.github.okeimind.shared.adapters.worm;

import java.time.Duration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.api.BackoffStrategy;
import software.amazon.awssdk.retries.api.RetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Clientes S3 da WORM do provedor, os dois com os prazos configurados: o de gravação manda cada
 * requisição uma vez só, e o de leitura repete até o número configurado de tentativas.
 */
final class S3WormClients implements AutoCloseable {

  private static final BackoffStrategy BACKOFF =
      BackoffStrategy.exponentialDelay(Duration.ofMillis(100), Duration.ofSeconds(1));

  private final SdkHttpClient http;
  private final S3Client writer;
  private final S3Client reader;

  S3WormClients(S3WormProperties.Settings settings) {
    this.http =
        UrlConnectionHttpClient.builder()
            .connectionTimeout(settings.connectTimeout())
            .socketTimeout(settings.readTimeout())
            .build();
    this.writer = client(settings, AwsRetryStrategy.doNotRetry());
    this.reader =
        client(
            settings,
            AwsRetryStrategy.standardRetryStrategy().toBuilder()
                .maxAttempts(settings.readAttempts())
                .backoffStrategy(BACKOFF)
                .throttlingBackoffStrategy(BACKOFF)
                .build());
  }

  private S3Client client(S3WormProperties.Settings settings, RetryStrategy retries) {
    // O prazo do soquete vale por leitura; o da tentativa corta a resposta que chega aos pingos
    Duration attempt = settings.connectTimeout().plus(settings.readTimeout());
    return S3Client.builder()
        .endpointOverride(settings.endpoint())
        .region(Region.of(settings.region()))
        .credentialsProvider(
            StaticCredentialsProvider.create(
                AwsBasicCredentials.create(settings.accessKey(), settings.secretKey())))
        .forcePathStyle(settings.pathStyleAccess())
        .httpClient(http)
        .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
        .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
        .serviceConfiguration(s3 -> s3.chunkedEncodingEnabled(false).expectContinueEnabled(false))
        .overrideConfiguration(
            override -> override.retryStrategy(retries).apiCallAttemptTimeout(attempt))
        .build();
  }

  /** Só para gravar objeto: uma requisição por chamada. */
  S3Client writer() {
    return writer;
  }

  /** Para ler, listar e consultar. */
  S3Client reader() {
    return reader;
  }

  @Override
  public void close() {
    writer.close();
    reader.close();
    http.close();
  }
}
