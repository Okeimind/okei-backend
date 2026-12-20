package io.github.okeimind.tenancy.environment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.abort;

import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.PresignedPut;
import io.github.okeimind.files.StorageEnvironment;
import io.github.okeimind.files.StoragePort;
import io.github.okeimind.files.StorageRouteNotFoundException;
import io.github.okeimind.files.StoredObjectNotFoundException;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.testing.LocalPorts;
import io.github.okeimind.testing.LocalPorts.Port;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Objetos de produção e de sandbox no SeaweedFS do {@code compose.yaml}, pela aplicação no perfil
 * {@code local}, com as rotas que o perfil grava: o {@link EnvironmentStorageAccess} grava cada
 * objeto no bucket {@code okei-<ambiente>-<classe>} do ambiente do escopo, nas quatro classes, e a
 * confirmação direta no S3 mostra o objeto só nesse bucket. A leitura com o escopo do outro
 * ambiente, mesmo com a chave exata, devolve ausência; a camada de API de teste do fim da classe a
 * traduz em 404, como faria uma rota.
 *
 * <p>Precisa do Compose de pé ({@code docker compose --env-file .okei-local/ports.env up -d
 * --wait}), nas portas do {@link LocalPorts}. Sem ele, o teste é pulado com aviso; com {@code
 * -Dokei.local.required=true}, falha.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = TestEnvironments.LOCAL)
@ActiveProfiles("local")
class EnvironmentStorageIT {

  /** As quatro classes de dado, fixas no teste. */
  private static final List<DataClass> DATA_CLASSES =
      List.of(
          DataClass.DOCUMENTS, DataClass.MANIFESTS, DataClass.EVIDENCE_IMAGES, DataClass.ANCHORS);

  /** Portas publicadas pelo Compose que o teste usa: banco principal e S3. */
  private static final List<Port> USED_PORTS = List.of(Port.POSTGRES, Port.S3);

  private static final LocalPorts PORTS = LocalPorts.of(repositoryRoot());

  private static final Path LOCAL_DIR = repositoryRoot().resolve(".okei-local");
  private static final SecureRandom RANDOM = new SecureRandom();

  private static final UUID ORGANIZATION = UUID.randomUUID();
  private static final UUID ACCOUNT = UUID.randomUUID();
  private static final TenantScope PRODUCTION =
      TenantScope.account("production", ORGANIZATION, ACCOUNT);
  private static final TenantScope SANDBOX = TenantScope.account("sandbox", ORGANIZATION, ACCOUNT);

  private static HttpClient http;

  @Autowired private EnvironmentStorageAccess access;
  @Autowired private StoragePort storage;
  @Autowired private DataSource dataSource;
  @Autowired private Environment environment;

  private static Path repositoryRoot() {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    return module.toAbsolutePath().getParent();
  }

  @DynamicPropertySource
  static void localPorts(DynamicPropertyRegistry registry) {
    PORTS.asVariables().forEach((name, value) -> registry.add(name, () -> value));
  }

  @BeforeAll
  static void requireTheComposeEnvironment() {
    List<String> missing = new ArrayList<>();
    if (!Files.isRegularFile(LOCAL_DIR.resolve("compose.env"))) {
      missing.add(".okei-local/compose.env");
    }
    for (Port port : USED_PORTS) {
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("127.0.0.1", PORTS.port(port)), 500);
      } catch (IOException e) {
        missing.add("127.0.0.1:" + PORTS.port(port));
      }
    }
    if (!missing.isEmpty()) {
      String message =
          "Ambiente local fora do ar (faltam "
              + missing
              + "). Rode scripts/dev-credentials.sh, scripts/dev-ports.sh, scripts/dev-pki.sh e"
              + " docker compose --env-file .okei-local/ports.env up -d --wait.";
      if (Boolean.getBoolean("okei.local.required")) {
        fail(message);
      }
      System.err.println("EnvironmentStorageIT pulado: " + message);
      abort(message);
    }
    http = HttpClient.newHttpClient();
  }

  @AfterAll
  static void closeHttp() {
    if (http != null) {
      http.close();
    }
  }

  @Test
  void eachObjectLandsInTheBucketOfTheScopeEnvironmentInEveryDataClass() throws SQLException {
    try (S3Client s3 = s3()) {
      for (DataClass dataClass : DATA_CLASSES) {
        for (TenantScope scope : List.of(PRODUCTION, SANDBOX)) {
          TenantScope other = scope == PRODUCTION ? SANDBOX : PRODUCTION;
          String key = access.key(scope, ACCOUNT.toString(), UUID.randomUUID().toString(), "o");
          byte[] content = randomBytes(48);

          access.put(scope, dataClass, key, content, "application/octet-stream");
          try {
            assertThat(keysIn(s3, bucket(scope, dataClass)))
                .as(dataClass + " " + scope.environment())
                .contains(key);
            assertThat(keysIn(s3, bucket(other, dataClass))).doesNotContain(key);
            assertThat(access.get(scope, dataClass, key)).isEqualTo(content);
            assertThat(apiRead(() -> access.get(scope, dataClass, key))).isEqualTo(200);

            // O escopo do outro ambiente, com a chave exata: ausência, nos dois sentidos.
            assertThat(apiRead(() -> access.get(other, dataClass, key))).isEqualTo(404);
            assertThatThrownBy(() -> access.get(other, dataClass, key))
                .isInstanceOf(ObjectKeyRefusedException.class);
            // Segunda barreira: a porta, pedida direto com o outro ambiente, lê o outro bucket.
            assertThat(apiRead(() -> storage.get(environmentOf(other), dataClass, key)))
                .isEqualTo(404);
            assertThatThrownBy(() -> access.delete(other, dataClass, key))
                .isInstanceOf(ObjectKeyRefusedException.class);
            assertThat(keysIn(s3, bucket(scope, dataClass))).contains(key);
          } finally {
            access.delete(scope, dataClass, key);
          }
          assertThat(keysIn(s3, bucket(scope, dataClass))).doesNotContain(key);
        }
      }
    }
  }

  /**
   * A URL pré-assinada de PUT do sandbox grava só no bucket do sandbox. A mesma URL, com o bucket
   * de produção no caminho ou com outra chave, é recusada pelo storage.
   */
  @Test
  void sandboxPresignedPutWritesOnlyInTheSandboxBucketAndRefusesAnotherPathOrBucket()
      throws Exception {
    String key = access.key(SANDBOX, ACCOUNT.toString(), UUID.randomUUID().toString(), "upload");
    String otherKey = key.substring(0, key.lastIndexOf('/')) + "/other";
    PresignedPut put = access.presignPut(SANDBOX, DataClass.DOCUMENTS, key);
    String sandboxBucket = bucket(SANDBOX, DataClass.DOCUMENTS);
    String productionBucket = bucket(PRODUCTION, DataClass.DOCUMENTS);
    URI url = put.url();
    assertThat(url.getRawPath()).isEqualTo("/" + sandboxBucket + "/" + key);

    try (S3Client s3 = s3()) {
      try {
        URI productionUrl = withPath(url, "/" + productionBucket + "/" + key);
        URI otherKeyUrl = withPath(url, "/" + sandboxBucket + "/" + otherKey);
        URI productionKeyUrl =
            withPath(
                url, "/" + productionBucket + "/production" + key.substring("sandbox".length()));

        assertThat(httpPut(productionUrl, randomBytes(16)).statusCode()).isEqualTo(403);
        assertThat(httpPut(otherKeyUrl, randomBytes(16)).statusCode()).isEqualTo(403);
        assertThat(httpPut(productionKeyUrl, randomBytes(16)).statusCode()).isEqualTo(403);
        byte[] content = randomBytes(32);
        assertThat(httpPut(url, content).statusCode()).isEqualTo(200);

        assertThat(keysIn(s3, sandboxBucket)).contains(key).doesNotContain(otherKey);
        assertThat(keysIn(s3, productionBucket))
            .doesNotContain(key)
            .noneMatch(stored -> stored.endsWith(key.substring("sandbox".length())));
        assertThat(access.get(SANDBOX, DataClass.DOCUMENTS, key)).isEqualTo(content);
      } finally {
        access.delete(SANDBOX, DataClass.DOCUMENTS, key);
      }
    }
  }

  /**
   * Sem a rota do par, a operação falha e nada é gravado em nenhum bucket da classe: não há bucket
   * padrão. A rota é tirada e devolvida pelo administrador do banco do Compose, com o mesmo id.
   */
  @Test
  void missingRouteFailsAndWritesNothing() throws SQLException {
    Map<String, String> route = route("sandbox", "manifests");
    String key = access.key(SANDBOX, ACCOUNT.toString(), UUID.randomUUID().toString(), "m");
    try (S3Client s3 = s3()) {
      Map<String, List<String>> before = manifests(s3);
      adminUpdate(
          "DELETE FROM public.storage_location WHERE environment = 'sandbox'"
              + " AND data_class = 'manifests'");
      try {
        assertThatThrownBy(() ->
                access.put(SANDBOX, DataClass.MANIFESTS, key, randomBytes(8), "application/pdf"))
            .isInstanceOf(StorageRouteNotFoundException.class);
        assertThatThrownBy(() -> access.presignPut(SANDBOX, DataClass.MANIFESTS, key))
            .isInstanceOf(StorageRouteNotFoundException.class);
      } finally {
        restoreRoute(route);
      }
      assertThat(manifests(s3)).isEqualTo(before);
    }
  }

  // Camada de API de teste

  /** Status que uma rota de leitura devolveria: 200 com o objeto, 404 na ausência. */
  private static int apiRead(Supplier<byte[]> read) {
    try {
      read.get();
      return 200;
    } catch (ObjectKeyRefusedException | StoredObjectNotFoundException absent) {
      return 404;
    }
  }

  // Apoio

  private static StorageEnvironment environmentOf(TenantScope scope) {
    return StorageEnvironment.fromValue(scope.environment());
  }

  private static String bucket(TenantScope scope, DataClass dataClass) {
    return "okei-" + scope.environment() + "-" + dataClass.value();
  }

  private Map<String, List<String>> manifests(S3Client s3) {
    Map<String, List<String>> objects = new LinkedHashMap<>();
    for (TenantScope scope : List.of(PRODUCTION, SANDBOX)) {
      String bucket = bucket(scope, DataClass.MANIFESTS);
      objects.put(bucket, keysIn(s3, bucket));
    }
    return objects;
  }

  private static List<String> keysIn(S3Client s3, String bucket) {
    return s3.listObjectsV2Paginator(request -> request.bucket(bucket)).contents().stream()
        .map(S3Object::key)
        .toList();
  }

  /** Cliente S3 com o endpoint e a região da rota de documentos do sandbox do perfil local. */
  private S3Client s3() throws SQLException {
    Map<String, String> route = route("sandbox", "documents");
    return S3Client.builder()
        .endpointOverride(URI.create(route.get("endpoint")))
        .region(Region.of(route.get("region")))
        .forcePathStyle(true)
        .credentialsProvider(
            StaticCredentialsProvider.create(
                AwsBasicCredentials.create(
                    environment.getRequiredProperty("okei.storage.s3.access-key"),
                    environment.getRequiredProperty("okei.storage.s3.secret-key"))))
        .httpClient(UrlConnectionHttpClient.create())
        .build();
  }

  private Map<String, String> route(String env, String dataClass) throws SQLException {
    try (Connection connection = dataSource.getConnection();
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT id::text, provider, endpoint, region, bucket FROM public.storage_location"
                    + " WHERE environment = ? AND data_class = ?")) {
      statement.setString(1, env);
      statement.setString(2, dataClass);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).as("rota local " + env + " " + dataClass).isTrue();
        Map<String, String> route = new LinkedHashMap<>();
        route.put("id", result.getString(1));
        route.put("provider", result.getString(2));
        route.put("endpoint", result.getString(3));
        route.put("region", result.getString(4));
        route.put("bucket", result.getString(5));
        route.put("environment", env);
        route.put("data_class", dataClass);
        return route;
      }
    }
  }

  private void restoreRoute(Map<String, String> route) throws SQLException {
    try (Connection admin = admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO public.storage_location"
                    + " (id, provider, endpoint, region, bucket, environment, data_class)"
                    + " VALUES (?::uuid, ?, ?, ?, ?, ?, ?)")) {
      int i = 1;
      for (String column :
          List.of("id", "provider", "endpoint", "region", "bucket", "environment", "data_class")) {
        statement.setString(i++, route.get(column));
      }
      statement.executeUpdate();
    }
  }

  private void adminUpdate(String sql) throws SQLException {
    try (Connection admin = admin();
        PreparedStatement statement = admin.prepareStatement(sql)) {
      statement.executeUpdate();
    }
  }

  /** Administrador do banco do Compose, o mesmo usuário do Flyway do perfil local. */
  private Connection admin() throws SQLException {
    return DriverManager.getConnection(
        environment.getRequiredProperty("spring.datasource.url"),
        environment.getRequiredProperty("spring.flyway.user"),
        environment.getRequiredProperty("spring.flyway.password"));
  }

  private static URI withPath(URI url, String path) {
    return URI.create(
        url.getScheme() + "://" + url.getRawAuthority() + path + "?" + url.getRawQuery());
  }

  private static HttpResponse<String> httpPut(URI url, byte[] content) throws Exception {
    return http.send(
        HttpRequest.newBuilder(url).PUT(HttpRequest.BodyPublishers.ofByteArray(content)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static byte[] randomBytes(int size) {
    byte[] bytes = new byte[size];
    RANDOM.nextBytes(bytes);
    return bytes;
  }
}
