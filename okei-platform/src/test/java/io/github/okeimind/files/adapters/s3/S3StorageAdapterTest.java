package io.github.okeimind.files.adapters.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.StorageEnvironment;
import io.github.okeimind.files.internal.StorageLocation;
import io.github.okeimind.files.internal.StorageRouter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;

/** Adaptador S3 sem storage: clientes S3 falsos e rotas em memória. */
class S3StorageAdapterTest {

  private static final UUID ROUTE_ID = UUID.randomUUID();
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-03-02T12:00:00Z"), ZoneOffset.UTC);
  private static final S3StorageProperties PROPERTIES =
      new S3StorageProperties("test-access-key", "test-secret-key", true, Duration.ofMinutes(15));

  private final AtomicReference<StorageLocation> row =
      new AtomicReference<>(route("http://storage.test:8333"));
  private final AtomicInteger lookups = new AtomicInteger();
  private final List<S3Client> created = new ArrayList<>();
  private final SdkHttpClient httpClient = mock(SdkHttpClient.class);
  private final S3StorageAdapter adapter =
      new S3StorageAdapter(
          new StorageRouter((environment, dataClass) -> {
            lookups.incrementAndGet();
            return Optional.of(row.get());
          }),
          PROPERTIES,
          CLOCK,
          httpClient,
          location -> {
            S3Client client = mock(S3Client.class);
            created.add(client);
            return client;
          });

  private static StorageLocation route(String endpoint) {
    return new StorageLocation(
        ROUTE_ID,
        "local",
        URI.create(endpoint),
        "us-east-1",
        "okei-production-documents",
        StorageEnvironment.PRODUCTION,
        DataClass.DOCUMENTS);
  }

  @AfterEach
  void close() {
    adapter.close();
  }

  @ParameterizedTest
  @ValueSource(strings = {"a/../b", "a//b", "/a", "a/./b", "nome@example.test"})
  void invalidKeyIsRefusedByEveryOperationBeforeTheRouteIsRead(String key) {
    byte[] content = "conteúdo".getBytes(StandardCharsets.UTF_8);
    StorageEnvironment environment = StorageEnvironment.PRODUCTION;
    DataClass documents = DataClass.DOCUMENTS;

    assertThatThrownBy(() -> adapter.put(environment, documents, key, content, "text/plain"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> adapter.get(environment, documents, key))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> adapter.delete(environment, documents, key))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> adapter.presignPut(environment, documents, key))
        .isInstanceOf(IllegalArgumentException.class);

    assertThat(lookups).hasValue(0);
    assertThat(created).isEmpty();
  }

  @Test
  void reusesTheClientWhileTheRouteRowIsTheSame() {
    adapter.delete(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, "a/b");
    adapter.delete(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, "a/c");

    assertThat(created).hasSize(1);
    verify(created.getFirst(), never()).close();
  }

  @Test
  void closesTheClientOfARouteRowThatChanged() {
    adapter.delete(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, "a/b");
    row.set(route("http://other-storage.test:8333"));

    adapter.delete(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, "a/b");

    assertThat(created).hasSize(2);
    verify(created.get(0)).close();
    verify(created.get(1), never()).close();
    verify(created.get(1))
        .deleteObject(ArgumentMatchers.<Consumer<DeleteObjectRequest.Builder>>any());
  }

  @Test
  void closeReleasesTheClientsAndTheHttpClient() {
    adapter.delete(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, "a/b");

    adapter.close();

    verify(created.getFirst()).close();
    verify(httpClient).close();
  }
}
