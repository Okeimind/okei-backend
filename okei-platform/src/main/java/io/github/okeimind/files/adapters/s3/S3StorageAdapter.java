package io.github.okeimind.files.adapters.s3;

import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.PresignedPut;
import io.github.okeimind.files.StorageEnvironment;
import io.github.okeimind.files.StorageException;
import io.github.okeimind.files.StoragePort;
import io.github.okeimind.files.StoredObject;
import io.github.okeimind.files.StoredObjectNotFoundException;
import io.github.okeimind.files.internal.ObjectKeys;
import io.github.okeimind.files.internal.StorageLocation;
import io.github.okeimind.files.internal.StorageRouter;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

/**
 * {@link StoragePort} sobre storage S3-compatível. Cada operação valida a chave, pede a rota ao
 * {@link StorageRouter} e usa o cliente S3 dessa rota (endpoint, região e bucket da linha de {@code
 * storage_location}). Os clientes ficam em cache pelo id da rota. Quando a linha de um id muda, o
 * cliente antigo é fechado e substituído; uma operação que ainda o usava pode falhar com {@link
 * StorageException}.
 *
 * <p>Erro do SDK vira {@link StorageException}, e objeto ausente na leitura vira {@link
 * StoredObjectNotFoundException}.
 */
public class S3StorageAdapter implements StoragePort, AutoCloseable {

  private final StorageRouter router;
  private final AwsBasicCredentials credentials;
  private final boolean pathStyleAccess;
  private final S3PutPresigner presigner;
  private final SdkHttpClient httpClient;
  private final Function<StorageLocation, S3Client> clientFactory;
  private final Map<UUID, RouteClient> clients = new ConcurrentHashMap<>();

  /** Cliente S3 de uma rota, com a linha de {@code storage_location} que o configurou. */
  private record RouteClient(StorageLocation location, S3Client client) {}

  public S3StorageAdapter(StorageRouter router, S3StorageProperties properties, Clock clock) {
    this(router, properties, clock, UrlConnectionHttpClient.create(), null);
  }

  /** Para teste: {@code clientFactory} substitui a criação do cliente S3 de cada rota. */
  S3StorageAdapter(
      StorageRouter router,
      S3StorageProperties properties,
      Clock clock,
      SdkHttpClient httpClient,
      @Nullable Function<StorageLocation, S3Client> clientFactory) {
    this.router = Objects.requireNonNull(router, "router");
    this.credentials = AwsBasicCredentials.create(properties.accessKey(), properties.secretKey());
    this.pathStyleAccess = properties.pathStyleAccess();
    this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
    this.clientFactory = clientFactory == null ? this::newClient : clientFactory;
    this.presigner =
        new S3PutPresigner(
            credentials,
            properties.pathStyleAccess(),
            properties.presignedPutTtl(),
            Objects.requireNonNull(clock, "clock"));
  }

  @Override
  public StoredObject put(
      StorageEnvironment environment,
      DataClass dataClass,
      String key,
      byte[] content,
      String contentType) {
    ObjectKeys.requireValid(key);
    Objects.requireNonNull(content, "content");
    Objects.requireNonNull(contentType, "contentType");
    StorageLocation route = router.route(environment, dataClass);
    try {
      clientOf(route)
          .putObject(
              request -> request.bucket(route.bucket()).key(key).contentType(contentType),
              RequestBody.fromBytes(content));
    } catch (SdkException error) {
      throw failure("put", route, error);
    }
    return new StoredObject(route.id(), key);
  }

  @Override
  public byte[] get(StorageEnvironment environment, DataClass dataClass, String key) {
    ObjectKeys.requireValid(key);
    StorageLocation route = router.route(environment, dataClass);
    try {
      return clientOf(route)
          .getObjectAsBytes(request -> request.bucket(route.bucket()).key(key))
          .asByteArray();
    } catch (NoSuchKeyException error) {
      throw new StoredObjectNotFoundException(route.id(), key, error);
    } catch (SdkException error) {
      throw failure("get", route, error);
    }
  }

  @Override
  public void delete(StorageEnvironment environment, DataClass dataClass, String key) {
    ObjectKeys.requireValid(key);
    StorageLocation route = router.route(environment, dataClass);
    try {
      clientOf(route).deleteObject(request -> request.bucket(route.bucket()).key(key));
    } catch (SdkException error) {
      throw failure("delete", route, error);
    }
  }

  @Override
  public PresignedPut presignPut(StorageEnvironment environment, DataClass dataClass, String key) {
    ObjectKeys.requireValid(key);
    StorageLocation route = router.route(environment, dataClass);
    S3PutPresigner.Signed signed = presigner.presignPut(route, key);
    return new PresignedPut(signed.url(), signed.expiresAt(), route.id(), key);
  }

  @Override
  public void close() {
    clients.values().forEach(routeClient -> routeClient.client().close());
    clients.clear();
    httpClient.close();
  }

  private S3Client clientOf(StorageLocation route) {
    return clients
        .compute(
            route.id(),
            (id, current) -> {
              if (current != null && current.location().equals(route)) {
                return current;
              }
              if (current != null) {
                current.client().close();
              }
              return new RouteClient(route, clientFactory.apply(route));
            })
        .client();
  }

  private S3Client newClient(StorageLocation location) {
    return S3Client.builder()
        .endpointOverride(location.endpoint())
        .region(Region.of(location.region()))
        .credentialsProvider(StaticCredentialsProvider.create(credentials))
        .forcePathStyle(pathStyleAccess)
        .httpClient(httpClient)
        .build();
  }

  private static StorageException failure(
      String operation, StorageLocation route, SdkException error) {
    return new StorageException(
        "Storage " + operation + " failed in storage location " + route.id(), error);
  }
}
