package io.github.okeimind.files.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.PresignedPut;
import io.github.okeimind.files.StorageEnvironment;
import io.github.okeimind.files.StoragePort;
import io.github.okeimind.files.StorageRouteNotFoundException;
import io.github.okeimind.files.StoredObject;
import io.github.okeimind.files.StoredObjectNotFoundException;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.tenancy.environment.EnvironmentStorageAccess;
import io.github.okeimind.testing.ContainerStartup;
import io.github.okeimind.testing.LoopbackContainer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Porta de storage sobre o PostgreSQL com as migrações reais e o SeaweedFS, pela aplicação Spring
 * com a configuração automática do adaptador S3. A aplicação lê as rotas como {@code app_api}.
 *
 * <p>O teste faz o papel da configuração do ambiente: grava as rotas em {@code storage_location} e
 * cria os buckets, sem versionamento. As credenciais do S3 são geradas a cada execução.
 *
 * <p>O SeaweedFS confere o vencimento da URL pré-assinada pelo relógio real. O relógio da aplicação
 * parte do relógio real e o teste o recua para gerar uma URL já vencida.
 */
@Testcontainers
class StorageRoutingIT {

  private static final String SEAWEEDFS_IMAGE = "chrislusf/seaweedfs:4.57";
  private static final int S3_PORT = 8333;
  private static final String REGION = "us-east-1";
  private static final Duration PRESIGNED_PUT_TTL = Duration.ofSeconds(30);

  private static final String PRODUCTION_DOCUMENTS = "okei-production-documents";
  private static final String SANDBOX_DOCUMENTS = "okei-sandbox-documents";
  private static final String SANDBOX_MANIFESTS = "okei-sandbox-manifests";

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String ACCESS_KEY = "test" + randomHex(8);
  private static final String SECRET_KEY = randomHex(24);

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  @Container
  private static final GenericContainer<?> SEAWEEDFS =
      ContainerStartup.waitingFor(
          new LoopbackContainer(DockerImageName.parse(SEAWEEDFS_IMAGE))
              .withEnv("AWS_ACCESS_KEY_ID", ACCESS_KEY)
              .withEnv("AWS_SECRET_ACCESS_KEY", SECRET_KEY)
              .withCommand(
                  "mini",
                  "-dir=/data",
                  "-master.telemetry=false",
                  "-admin.ui=false",
                  "-webdav=false",
                  "-mq.broker=false")
              .withExposedPorts(S3_PORT),
          Wait.forHttp("/healthz").forPort(S3_PORT).forStatusCode(200));

  private static final TestClock CLOCK = new TestClock();
  private static final UuidV7Generator IDS = new UuidV7Generator(Clock.systemUTC());

  private static MigratedPostgres database;
  private static S3Client s3;
  private static ConfigurableApplicationContext application;
  private static StoragePort storage;
  private static UUID productionDocumentsRoute;
  private static UUID sandboxDocumentsRoute;

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    s3 =
        S3Client.builder()
            .endpointOverride(URI.create(s3Endpoint()))
            .region(Region.of(REGION))
            .credentialsProvider(
                StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
            .forcePathStyle(true)
            .build();
    for (String bucket : List.of(PRODUCTION_DOCUMENTS, SANDBOX_DOCUMENTS, SANDBOX_MANIFESTS)) {
      s3.createBucket(request -> request.bucket(bucket));
    }
    productionDocumentsRoute =
        insertRoute(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, PRODUCTION_DOCUMENTS);
    sandboxDocumentsRoute =
        insertRoute(StorageEnvironment.SANDBOX, DataClass.DOCUMENTS, SANDBOX_DOCUMENTS);

    application =
        new SpringApplicationBuilder(StorageApplication.class)
            .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
            .web(WebApplicationType.NONE)
            .bannerMode(Banner.Mode.OFF)
            .run(
                "--spring.autoconfigure.exclude=",
                "--spring.flyway.enabled=false",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=app_api",
                "--spring.datasource.password=" + database.passwordOf("app_api"),
                "--okei.storage.s3.access-key=" + ACCESS_KEY,
                "--okei.storage.s3.secret-key=" + SECRET_KEY,
                "--okei.storage.s3.path-style-access=true",
                "--okei.storage.s3.presigned-put-ttl=" + PRESIGNED_PUT_TTL);
    storage = application.getBean(StoragePort.class);
  }

  @AfterAll
  static void stop() {
    if (application != null) {
      application.close();
    }
    if (s3 != null) {
      s3.close();
    }
  }

  @Test
  void productionAndSandboxObjectsLandInDifferentBuckets() {
    String productionKey = key(StorageEnvironment.PRODUCTION);
    String sandboxKey = key(StorageEnvironment.SANDBOX);
    byte[] productionContent = randomBytes(64);
    byte[] sandboxContent = randomBytes(64);

    StoredObject production =
        storage.put(
            StorageEnvironment.PRODUCTION,
            DataClass.DOCUMENTS,
            productionKey,
            productionContent,
            "application/pdf");
    StoredObject sandbox =
        storage.put(
            StorageEnvironment.SANDBOX,
            DataClass.DOCUMENTS,
            sandboxKey,
            sandboxContent,
            "application/pdf");

    assertThat(production).isEqualTo(new StoredObject(productionDocumentsRoute, productionKey));
    assertThat(sandbox).isEqualTo(new StoredObject(sandboxDocumentsRoute, sandboxKey));
    assertThat(keysIn(PRODUCTION_DOCUMENTS)).contains(productionKey).doesNotContain(sandboxKey);
    assertThat(keysIn(SANDBOX_DOCUMENTS)).contains(sandboxKey).doesNotContain(productionKey);
    assertThat(objectIn(PRODUCTION_DOCUMENTS, productionKey)).isEqualTo(productionContent);
    assertThat(objectIn(SANDBOX_DOCUMENTS, sandboxKey)).isEqualTo(sandboxContent);
    assertThat(storage.get(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, productionKey))
        .isEqualTo(productionContent);
    assertThat(storage.get(StorageEnvironment.SANDBOX, DataClass.DOCUMENTS, sandboxKey))
        .isEqualTo(sandboxContent);
  }

  @Test
  void sameKeyInBothEnvironmentsKeepsOneObjectInEachBucket() {
    String key = "shared/" + UUID.randomUUID() + "/original";
    byte[] productionContent = randomBytes(32);
    byte[] sandboxContent = randomBytes(32);

    storage.put(
        StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, key, productionContent, "text/plain");
    storage.put(StorageEnvironment.SANDBOX, DataClass.DOCUMENTS, key, sandboxContent, "text/plain");

    assertThat(storage.get(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, key))
        .isEqualTo(productionContent);
    assertThat(storage.get(StorageEnvironment.SANDBOX, DataClass.DOCUMENTS, key))
        .isEqualTo(sandboxContent);
  }

  @Test
  void combinationWithoutRouteFailsWithoutWritingAnywhere() {
    Map<String, List<String>> before = allObjects();
    String key = key(StorageEnvironment.SANDBOX);

    assertThatThrownBy(() ->
            storage.put(
                StorageEnvironment.SANDBOX,
                DataClass.MANIFESTS,
                key,
                randomBytes(16),
                "application/pdf"))
        .isInstanceOf(StorageRouteNotFoundException.class)
        .hasMessage("No storage route for environment sandbox and data class manifests");
    assertThatThrownBy(
            () -> storage.presignPut(StorageEnvironment.PRODUCTION, DataClass.ANCHORS, key))
        .isInstanceOf(StorageRouteNotFoundException.class);
    assertThatThrownBy(() -> storage.get(StorageEnvironment.SANDBOX, DataClass.MANIFESTS, key))
        .isInstanceOf(StorageRouteNotFoundException.class);

    assertThat(allObjects()).isEqualTo(before);
  }

  @Test
  void deleteRemovesTheObject() {
    String key = key(StorageEnvironment.SANDBOX);
    storage.put(StorageEnvironment.SANDBOX, DataClass.DOCUMENTS, key, randomBytes(8), "text/plain");

    storage.delete(StorageEnvironment.SANDBOX, DataClass.DOCUMENTS, key);
    storage.delete(StorageEnvironment.SANDBOX, DataClass.DOCUMENTS, key);

    assertThat(keysIn(SANDBOX_DOCUMENTS)).doesNotContain(key);
    assertThatThrownBy(() -> storage.get(StorageEnvironment.SANDBOX, DataClass.DOCUMENTS, key))
        .isInstanceOf(StoredObjectNotFoundException.class);
  }

  @Test
  void presignedPutWorksBeforeTheDeadlineAndIsRefusedAfterIt() throws Exception {
    String key = key(StorageEnvironment.PRODUCTION);
    byte[] content = randomBytes(48);

    Instant now = Clock.systemUTC().instant();
    CLOCK.set(now);
    PresignedPut valid =
        storage.presignPut(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, key);

    assertThat(valid.storageLocationId()).isEqualTo(productionDocumentsRoute);
    assertThat(valid.key()).isEqualTo(key);
    assertThat(valid.expiresAt())
        .isEqualTo(now.truncatedTo(ChronoUnit.SECONDS).plus(PRESIGNED_PUT_TTL));
    assertThat(valid.url().getRawQuery())
        .contains("X-Amz-Expires=" + PRESIGNED_PUT_TTL.toSeconds());
    assertThat(put(valid.url(), content).statusCode()).isEqualTo(200);
    assertThat(storage.get(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, key))
        .isEqualTo(content);

    // Assinada um segundo além do prazo no passado: o storage já a considera vencida.
    CLOCK.set(now.minus(PRESIGNED_PUT_TTL).minusSeconds(1));
    PresignedPut expired =
        storage.presignPut(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, key);

    assertThat(expired.expiresAt()).isBefore(now);
    HttpResponse<String> refused = put(expired.url(), randomBytes(48));
    assertThat(refused.statusCode()).isEqualTo(403);
    assertThat(refused.body()).contains("expired");
    assertThat(storage.get(StorageEnvironment.PRODUCTION, DataClass.DOCUMENTS, key))
        .isEqualTo(content);
  }

  @Test
  void aBucketServesOnlyOneRoute() {
    assertThatThrownBy(() ->
            insertRoute(StorageEnvironment.SANDBOX, DataClass.MANIFESTS, PRODUCTION_DOCUMENTS))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("storage_location_bucket_key");
    assertThatThrownBy(
            () -> insertRoute(StorageEnvironment.SANDBOX, DataClass.DOCUMENTS, SANDBOX_MANIFESTS))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("storage_location_route_key");
  }

  /**
   * A restrição de bucket único compara o endpoint como texto, então o endpoint só entra na forma
   * normalizada: grafias do mesmo endereço não abrem uma segunda rota para o mesmo bucket.
   */
  @Test
  void endpointIsAcceptedOnlyInTheNormalizedForm() throws SQLException {
    for (String endpoint :
        List.of(
            "https://storage.test",
            "http://storage.test:8333",
            "https://storage.test:8443/s3",
            "http://127.0.0.1:28333",
            "http://localhost:28333")) {
      assertThat(endpointAccepted(endpoint)).as(endpoint).isTrue();
    }
    for (String endpoint :
        List.of(
            "https://storage.test/",
            "https://Storage.test",
            "HTTPS://storage.test",
            "https://storage.test:443",
            "http://storage.test:80",
            "https://user:secret@storage.test",
            "https://storage.test/s3/",
            "https://storage.test?x=1",
            "ftp://storage.test")) {
      assertThat(endpointAccepted(endpoint)).as(endpoint).isFalse();
    }
  }

  @Test
  void migrationsApplyInOrderAndOnlyRuntimeRolesThatStoreObjectsReadTheRoutes()
      throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank")) {
      List<String> versions = new ArrayList<>();
      while (result.next()) {
        versions.add(result.getString(1));
      }
      assertThat(versions)
          .containsExactly(
              "1", "2", "3", "4", "5", "6", "7", "10", "11", "12", "13", "14", "15", "16", "19",
              "21", "22", "23", "24", "27", "28", "29");
    }
    for (String role : List.of("app_api", "app_worker", "app_seal")) {
      assertThat(canSelectRoutes(role)).as(role).isTrue();
    }
    assertThat(canSelectRoutes("app_validator")).isFalse();
  }

  /** A configuração automática liga o componente de acesso sobre a porta, nos buckets do par. */
  @Test
  void environmentComponentFromTheContextWritesInTheBucketOfTheScope() {
    EnvironmentStorageAccess access = application.getBean(EnvironmentStorageAccess.class);
    TenantScope sandbox = TenantScope.account("sandbox", UUID.randomUUID(), UUID.randomUUID());
    String key = access.key(sandbox, UUID.randomUUID().toString(), "original");

    StoredObject stored =
        access.put(sandbox, DataClass.DOCUMENTS, key, randomBytes(16), "application/pdf");

    assertThat(stored).isEqualTo(new StoredObject(sandboxDocumentsRoute, key));
    assertThat(keysIn(SANDBOX_DOCUMENTS)).contains(key);
    assertThat(keysIn(PRODUCTION_DOCUMENTS)).doesNotContain(key);
  }

  /**
   * Nenhuma classe do sandbox aponta para um bucket de produção, nem pelas rotas que a configuração
   * do perfil {@code local} grava nem pela configuração dos outros perfis. Para cada perfil, o
   * teste sobe um contexto só com a configuração dele, lê os locais e os placeholders do Flyway que
   * ela define e aplica as migrações com eles num banco novo do mesmo cluster. As rotas esperadas
   * do perfil local ficam fixas no teste; nos outros perfis, a migração não grava rota nenhuma, e
   * cada ambiente grava as suas.
   */
  @Test
  void noSandboxClassRoutesToAProductionBucketInAnyProfileConfiguration() throws SQLException {
    for (String profile : List.of("local", "api", "worker", "seal", "validator", "keystore", "")) {
      FlywayConfiguration flyway = flywayConfigurationOf(profile);
      String locations = flyway.locations();
      List<String> routes = routesAfterMigrating(profile, flyway);

      if (profile.equals("local")) {
        assertThat(flyway.placeholders()).as(profile).containsOnlyKeys("okei_s3_endpoint");
        assertThat(routes).as(profile).containsExactlyInAnyOrderElementsOf(LOCAL_ROUTES);
      } else {
        assertThat(locations).as(profile).doesNotContain("db/local");
        assertThat(routes).as(profile).isEmpty();
      }
      List<String> productionBuckets =
          routes.stream()
              .filter(route -> route.startsWith("production "))
              .map(route -> route.substring(route.lastIndexOf(' ') + 1))
              .toList();
      for (String route : routes) {
        if (route.startsWith("sandbox ")) {
          String bucket = route.substring(route.lastIndexOf(' ') + 1);
          assertThat(bucket).as(profile + ": " + route).startsWith("okei-sandbox-");
          assertThat(productionBuckets).as(profile + ": " + route).doesNotContain(bucket);
        }
      }
    }
  }

  /** Rotas do perfil local, como {@code ambiente classe bucket}. Lista fixa no teste. */
  private static final List<String> LOCAL_ROUTES =
      List.of(
          "production documents okei-production-documents",
          "production manifests okei-production-manifests",
          "production evidence-images okei-production-evidence-images",
          "production anchors okei-production-anchors",
          "sandbox documents okei-sandbox-documents",
          "sandbox manifests okei-sandbox-manifests",
          "sandbox evidence-images okei-sandbox-evidence-images",
          "sandbox anchors okei-sandbox-anchors");

  /** Locais e placeholders do Flyway definidos pela configuração de um perfil. */
  private record FlywayConfiguration(String locations, Map<String, String> placeholders) {}

  /**
   * Locais e placeholders do Flyway que a configuração do perfil define, lidos de um contexto que
   * carrega só os arquivos de configuração, sem configuração automática. Sem a propriedade de
   * locais, vale o padrão do Flyway.
   */
  private static FlywayConfiguration flywayConfigurationOf(String profile) {
    SpringApplicationBuilder builder =
        new SpringApplicationBuilder(ConfigurationOnly.class)
            .web(WebApplicationType.NONE)
            .bannerMode(Banner.Mode.OFF)
            .properties(
                profile.equals("local")
                    ? TestEnvironments.LOCAL
                    : TestEnvironments.OUTSIDE_LOCAL_MODE);
    if (profile.equals("local")) {
      builder.properties(TestEnvironments.UNUSED_LOCAL_CREDENTIALS);
    }
    if (!profile.isEmpty()) {
      builder.profiles(profile);
    }
    try (ConfigurableApplicationContext context = builder.run()) {
      String locations =
          context.getEnvironment().getProperty("spring.flyway.locations", "classpath:db/migration");
      Map<String, String> placeholders =
          Binder.get(context.getEnvironment())
              .bind("spring.flyway.placeholders", Bindable.mapOf(String.class, String.class))
              .orElse(Map.of());
      return new FlywayConfiguration(locations, placeholders);
    }
  }

  /**
   * Aplica as migrações com os locais e placeholders dados num banco novo e devolve as rotas
   * gravadas.
   */
  private static List<String> routesAfterMigrating(String profile, FlywayConfiguration flyway)
      throws SQLException {
    String name = "routes_" + (profile.isEmpty() ? "default" : profile);
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("CREATE DATABASE " + name);
    }
    String url =
        "jdbc:postgresql://"
            + POSTGRES.getHost()
            + ":"
            + POSTGRES.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
            + "/"
            + name;
    Flyway.configure()
        .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations(flyway.locations().split("\\s*,\\s*"))
        .placeholders(flyway.placeholders())
        .load()
        .migrate();
    List<String> routes = new ArrayList<>();
    try (Connection connection =
            DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT environment || ' ' || data_class || ' ' || bucket"
                    + " FROM public.storage_location ORDER BY 1")) {
      while (result.next()) {
        routes.add(result.getString(1));
      }
    }
    return routes;
  }

  /** Fonte vazia: o contexto só carrega a configuração do perfil. */
  static class ConfigurationOnly {}

  // Apoio

  private static UUID insertRoute(
      StorageEnvironment environment, DataClass dataClass, String bucket) throws SQLException {
    UUID id = IDS.next();
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO public.storage_location"
                    + " (id, provider, endpoint, region, bucket, environment, data_class)"
                    + " VALUES (?, 'seaweedfs', ?, ?, ?, ?, ?)")) {
      statement.setObject(1, id);
      statement.setString(2, s3Endpoint());
      statement.setString(3, REGION);
      statement.setString(4, bucket);
      statement.setString(5, environment.value());
      statement.setString(6, dataClass.value());
      statement.executeUpdate();
    }
    return id;
  }

  /** Tenta gravar uma rota com o endpoint e desfaz. Falso se o CHECK do endpoint recusar. */
  private static boolean endpointAccepted(String endpoint) throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (PreparedStatement statement =
          admin.prepareStatement(
              "INSERT INTO public.storage_location"
                  + " (id, provider, endpoint, region, bucket, environment, data_class)"
                  + " VALUES (?, 'seaweedfs', ?, ?, 'okei-endpoint-check', 'sandbox', 'anchors')")) {
        statement.setObject(1, IDS.next());
        statement.setString(2, endpoint);
        statement.setString(3, REGION);
        statement.executeUpdate();
        return true;
      } catch (SQLException error) {
        if (String.valueOf(error.getMessage()).contains("storage_location_endpoint_check")) {
          return false;
        }
        throw error;
      } finally {
        admin.rollback();
      }
    }
  }

  private static boolean canSelectRoutes(String role) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT has_table_privilege(?, 'public.storage_location', 'SELECT')")) {
      statement.setString(1, role);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getBoolean(1);
      }
    }
  }

  private static String s3Endpoint() {
    return "http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(S3_PORT);
  }

  /** Chave no formato ilustrativo, só com identificadores gerados. */
  private static String key(StorageEnvironment environment) {
    return environment.value()
        + "/"
        + UUID.randomUUID()
        + "/"
        + UUID.randomUUID()
        + "/"
        + UUID.randomUUID()
        + "/original";
  }

  private static List<String> keysIn(String bucket) {
    return s3.listObjectsV2Paginator(request -> request.bucket(bucket)).contents().stream()
        .map(S3Object::key)
        .toList();
  }

  private static byte[] objectIn(String bucket, String key) {
    return s3.getObjectAsBytes(request -> request.bucket(bucket).key(key)).asByteArray();
  }

  private static Map<String, List<String>> allObjects() {
    return Map.of(
        PRODUCTION_DOCUMENTS, keysIn(PRODUCTION_DOCUMENTS),
        SANDBOX_DOCUMENTS, keysIn(SANDBOX_DOCUMENTS),
        SANDBOX_MANIFESTS, keysIn(SANDBOX_MANIFESTS));
  }

  private static HttpResponse<String> put(URI url, byte[] content) throws Exception {
    try (HttpClient http = HttpClient.newHttpClient()) {
      return http.send(
          HttpRequest.newBuilder(url).PUT(HttpRequest.BodyPublishers.ofByteArray(content)).build(),
          HttpResponse.BodyHandlers.ofString());
    }
  }

  private static byte[] randomBytes(int size) {
    byte[] bytes = new byte[size];
    RANDOM.nextBytes(bytes);
    return bytes;
  }

  private static String randomHex(int size) {
    return HexFormat.of().formatHex(randomBytes(size));
  }

  /** Relógio do teste: parte do relógio real e só muda quando o teste manda. */
  private static final class TestClock extends Clock {

    private final AtomicReference<Instant> now = new AtomicReference<>(Clock.systemUTC().instant());

    void set(Instant instant) {
      now.set(instant);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(now.get(), zone);
    }

    @Override
    public Instant instant() {
      return now.get();
    }
  }

  // Aplicação de teste. Sem @Configuration, para a varredura de componentes dos outros testes
  // não a encontrar; o SpringApplicationBuilder registra os métodos @Bean da classe de origem.

  /** Aplicação com o relógio do teste e a configuração automática do storage. */
  @EnableAutoConfiguration
  static class StorageApplication {

    @Bean
    Clock clock() {
      return CLOCK;
    }

    @Bean
    UuidV7Generator uuidV7Generator(Clock clock) {
      return new UuidV7Generator(clock);
    }
  }
}
