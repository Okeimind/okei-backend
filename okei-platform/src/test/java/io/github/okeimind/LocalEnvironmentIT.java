package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.TenantFixtures;
import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.StorageEnvironment;
import io.github.okeimind.files.StoragePort;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.SignerSubkeys;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampResult;
import io.github.okeimind.shared.adapters.tsa.TsaProperties;
import io.github.okeimind.shared.adapters.tsa.TsaTimestampAdapter;
import io.github.okeimind.shared.outbound.TestOutbound;
import io.github.okeimind.testing.LocalPorts;
import io.github.okeimind.testing.LocalPorts.Port;
import io.github.okeimind.testing.LocalProjectOwnership;
import io.github.okeimind.testing.MachineCredentialsFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.bouncycastle.asn1.cmp.PKIStatus;
import org.bouncycastle.tsp.TSPAlgorithms;
import org.bouncycastle.tsp.TimeStampRequest;
import org.bouncycastle.tsp.TimeStampRequestGenerator;
import org.bouncycastle.tsp.TimeStampResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.GetBucketVersioningResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Ambiente do {@code compose.yaml} de ponta a ponta, com a aplicação no perfil {@code local}
 * rodando no host.
 *
 * <p>O valor de {@code okei.environment} vem do teste, como o {@code OKEI_ENVIRONMENT=local} do
 * comando de execução: nenhum {@code application*.yml} o define.
 *
 * <p>Precisa do Compose de pé ({@code docker compose --env-file .okei-local/ports.env up -d
 * --wait}). As portas vêm do {@link LocalPorts}, a mesma fonte do Compose, e são entregues ao
 * contexto nas variáveis {@code OKEI_PORT_*} que o perfil {@code local} lê. Sem o Compose, o teste
 * é pulado com aviso; com {@code -Dokei.local.required=true}, falha.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {TestEnvironments.LOCAL, MachineCredentialsFilter.USE_MACHINE_CREDENTIALS})
@ActiveProfiles("local")
class LocalEnvironmentIT {

  private static final List<String> BUCKETS =
      List.of(
          "okei-production-documents",
          "okei-production-manifests",
          "okei-production-evidence-images",
          "okei-production-anchors",
          "okei-sandbox-documents",
          "okei-sandbox-manifests",
          "okei-sandbox-evidence-images",
          "okei-sandbox-anchors");

  private static final LocalPorts PORTS = LocalPorts.of(repositoryRoot());

  private static final URI MAILPIT_API = URI.create(PORTS.localhostUrl(Port.MAILPIT) + "/api/v1/");
  private static final URI TSA = URI.create(PORTS.localhostUrl(Port.TSA) + "/tsa");

  private static final Path LOCAL_DIR = repositoryRoot().resolve(".okei-local");

  private static HttpClient http;

  @Autowired private DataSource dataSource;
  @Autowired private Environment environment;
  @Autowired private JavaMailSender mailSender;
  @Autowired private StoragePort storage;
  @Autowired private Clock clock;

  private static Path repositoryRoot() {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    return module.toAbsolutePath().getParent();
  }

  @DynamicPropertySource
  static void localPorts(DynamicPropertyRegistry registry) {
    PORTS.asVariables().forEach((name, value) -> registry.add(name, () -> value));
  }

  /**
   * Antes de qualquer conexão: cada porta pertence ao projeto deste clone, a porta da LCR do
   * material é a do {@code ports.env} e os arquivos de {@code .okei-local/} existem.
   */
  @BeforeAll
  static void requireTheComposeEnvironment() {
    LocalProjectOwnership.requireComposeEnvironment(
        "LocalEnvironmentIT",
        repositoryRoot(),
        PORTS,
        List.of(Port.values()),
        List.of(
            "roles/api.env",
            "roles/worker.env",
            "roles/seal.env",
            "roles/validator.env",
            "roles/ops.env",
            "pki/pki.properties",
            "kms/master.key"),
        true);
    http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  }

  @AfterAll
  static void closeHttp() {
    if (http != null) {
      http.close();
    }
  }

  @Test
  void springSecurityLoggersStayAtInfoOrAbove() {
    SecurityLoggerLevels.assertInfoOrAbove("local");
  }

  @Test
  void connectsToTheMainDatabaseAsTheRuntimeRoleAfterTheMigrations() throws Exception {
    try (Connection connection = dataSource.getConnection();
        Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT current_user, current_database(),"
                    + " to_regprocedure('public.open_tenant_context(text,text,uuid,uuid)')"
                    + " IS NOT NULL")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getString(1)).isEqualTo("app_api");
      assertThat(result.getString(2)).isEqualTo("okei");
      assertThat(result.getBoolean(3)).as("V1 applied").isTrue();
    }
  }

  /** A aplicação inteira no perfil {@code local} e no papel dado, com o servidor web. */
  private static ConfigurableApplicationContext start(String role, Class<?>... extra) {
    List<String> arguments =
        new java.util.ArrayList<>(
            List.of(
                "--" + TestEnvironments.LOCAL,
                "--" + MachineCredentialsFilter.USE_MACHINE_CREDENTIALS,
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--okei.jobs.poll-interval=1h"));
    if (Set.of("worker", "seal").contains(role)) {
      // A TSA do Compose fica no loopback, e só estes dois papéis falam com ela
      arguments.add("--okei.outbound.allow-loopback=true");
    }
    PORTS.asVariables().forEach((name, value) -> arguments.add("--" + name + "=" + value));
    return new SpringApplicationBuilder(OkeiApplication.class)
        .sources(extra)
        .profiles("local", role)
        .run(arguments.toArray(String[]::new));
  }

  /**
   * Cada papel sobe de verdade, com o arquivo de credenciais dele, responde UP no health, que
   * consulta o banco, e está no banco principal com o próprio usuário.
   */
  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal", "validator"})
  void eachRoleStartsAndIsConnectedAsItsOwnDatabaseUser(String role) throws Exception {
    try (ConfigurableApplicationContext context = start(role);
        Connection connection = context.getBean(DataSource.class).getConnection();
        Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT current_user, session_user")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getString(1)).isEqualTo("app_" + role);
      assertThat(result.getString(2)).isEqualTo("app_" + role);

      String port = context.getEnvironment().getRequiredProperty("local.server.port");
      HttpResponse<String> health =
          http.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertThat(health.statusCode()).as(health.body()).isEqualTo(200);
      assertThat(health.body()).contains("\"status\":\"UP\"");
    }
  }

  /** Tratador de um tipo próprio do teste: guarda o usuário do banco que rodou o job. */
  static final class CurrentUserHandler implements JobHandler {

    static final String TYPE = "test.local-current-user";

    private final JdbcTemplate jdbc;
    private final Map<UUID, String> users = new ConcurrentHashMap<>();

    CurrentUserHandler(JdbcTemplate jdbc) {
      this.jdbc = jdbc;
    }

    @Override
    public String type() {
      return TYPE;
    }

    @Override
    public void handle(Job job) {
      users.put(job.id(), jdbc.queryForObject("SELECT current_user", String.class));
    }
  }

  /**
   * O {@code worker} reivindica, roda e conclui um job enfileirado pelo {@code app_api}, o único
   * papel que grava na fila, sem nenhuma troca de usuário no teste. O laço da fila roda já na
   * subida, em outra thread, e pode pegar o job antes do {@code runOnce} daqui: o teste espera o
   * job terminar.
   */
  @Test
  void workerProcessesAJobAsItsOwnDatabaseUser() throws Exception {
    UUID organization = UUID.randomUUID();
    UUID account = UUID.randomUUID();
    UUID job = UUID.randomUUID();
    try (Connection admin = admin()) {
      TenantFixtures.createOrganization(admin, organization, "worker", clock.instant());
      TenantFixtures.createAccount(
          admin, account, organization, "sandbox", "worker", clock.instant());
    }
    enqueueAsTheApi(job, organization, account);

    try (ConfigurableApplicationContext worker = start("worker", CurrentUserHandler.class)) {
      worker.getBean(JobRunner.class).runOnce();

      assertThat(finalStatus(job)).isEqualTo("done");
      assertThat(worker.getBean(CurrentUserHandler.class).users).containsEntry(job, "app_worker");
    }
  }

  /** Estado do job quando ele termina, ou o último lido depois de 30 segundos. */
  private String finalStatus(UUID job) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    try (Connection admin = admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT status FROM public.job WHERE id = ?")) {
      statement.setObject(1, job);
      while (true) {
        try (ResultSet result = statement.executeQuery()) {
          assertThat(result.next()).isTrue();
          String status = result.getString(1);
          if (Set.of("done", "failed").contains(status) || System.nanoTime() > deadline) {
            return status;
          }
        }
        Thread.sleep(50);
      }
    }
  }

  private Connection admin() throws SQLException {
    return DriverManager.getConnection(
        environment.getRequiredProperty("spring.datasource.url"),
        environment.getRequiredProperty("spring.flyway.user"),
        environment.getRequiredProperty("spring.flyway.password"));
  }

  /** Grava o job no contexto da conta, com a conexão do papel {@code api} deste contexto. */
  private void enqueueAsTheApi(UUID job, UUID organization, UUID account) throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement open =
              connection.prepareStatement(
                  "SELECT public.open_tenant_context('account', 'sandbox', ?, ?)");
          PreparedStatement insert =
              connection.prepareStatement(
                  "INSERT INTO public.job (id, organization_id, account_id, environment, type,"
                      + " payload, max_attempts, run_at, created_at) VALUES (?, ?, ?, 'sandbox', ?,"
                      + " '{}'::jsonb, 1, clock_timestamp(), clock_timestamp())")) {
        open.setObject(1, organization);
        open.setObject(2, account);
        open.execute();
        insert.setObject(1, job);
        insert.setObject(2, organization);
        insert.setObject(3, account);
        insert.setString(4, CurrentUserHandler.TYPE);
        assertThat(insert.executeUpdate()).isEqualTo(1);
        connection.commit();
      } catch (SQLException error) {
        connection.rollback();
        throw error;
      }
    }
  }

  /**
   * A ferramenta de operação no ambiente local: perfis {@code local} e {@code ops}, a senha do
   * {@code app_ops} do {@code roles/ops.env}, a conexão como {@code app_ops} e o provisionamento de
   * uma organização de sandbox, que nasce ativa.
   */
  @Test
  void opsToolConnectsAsTheOpsRoleAndProvisionsInTheComposeDatabase() throws Exception {
    java.util.function.Consumer<org.springframework.boot.builder.SpringApplicationBuilder> local =
        builder ->
            builder
                .profiles("local")
                .properties(
                    TestEnvironments.LOCAL, MachineCredentialsFilter.USE_MACHINE_CREDENTIALS);
    try (var context = io.github.okeimind.ops.cli.OpsToolHarness.openWith(local);
        Connection connection = context.getBean(DataSource.class).getConnection();
        Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT current_user")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getString(1)).isEqualTo("app_ops");
    }
    String operator;
    try (Connection connection = dataSource.getConnection();
        Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT id FROM public.operator WHERE status = 'active' ORDER BY id LIMIT 1")) {
      operator = result.next() ? result.getString(1) : null;
    }
    if (operator == null) {
      var bootstrap =
          io.github.okeimind.ops.cli.OpsToolHarness.runWith(
              local, "register-operator", "--bootstrap", "--name", "Operadora local");
      assertThat(bootstrap.exit()).as(bootstrap.err()).isZero();
      operator = bootstrap.value("Operador");
    }

    var created =
        io.github.okeimind.ops.cli.OpsToolHarness.runWith(
            local,
            "create-organization",
            "--environment",
            "sandbox",
            "--name",
            "Organização local " + UUID.randomUUID(),
            "--operator",
            operator);

    assertThat(created.exit()).as(created.err()).isZero();
    assertThat(created.value("Chave")).startsWith("ak_test_");
    UUID organization = created.id("Organização");
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      try (var open =
          connection.prepareStatement(
              "SELECT public.open_tenant_context('org', 'sandbox', ?, NULL)")) {
        open.setObject(1, organization);
        open.execute();
      }
      try (Statement statement = connection.createStatement();
          ResultSet result = statement.executeQuery("SELECT status FROM public.organization")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getString(1)).isEqualTo("active");
      } finally {
        connection.rollback();
      }
    }
  }

  @Test
  void connectsToTheKeystoreDatabase() throws Exception {
    try (Connection connection =
            DriverManager.getConnection(
                environment.getRequiredProperty("okei.keystore.datasource.url"),
                environment.getRequiredProperty("okei.keystore.datasource.username"),
                environment.getRequiredProperty("okei.keystore.datasource.password"));
        Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT current_database(), current_user")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getString(1)).isEqualTo("okei_keystore");
      assertThat(result.getString(2)).isEqualTo("ks_app");
    }
  }

  /**
   * Com o perfil {@code api} junto do {@code local}, a aplicação aplica as migrações de {@code
   * db/keystore} no {@code postgres-keystore} e o {@code KeyService} gera e desembrulha uma chave
   * com o KMS local e a chave mestra gerada pelo {@code scripts/dev-credentials.sh}.
   */
  @Nested
  @ActiveProfiles("api")
  class KeystoreWithTheApiRole {

    @Autowired private KeyService keys;
    @Autowired private Environment roleEnvironment;

    @Test
    void generatesAndUnwrapsASignerKeyInTheComposeKeystore() throws Exception {
      assertThat(roleEnvironment.getActiveProfiles()).containsExactly("local", "api");
      UUID account = UUID.randomUUID();

      UUID keyRef = keys.create(account, KeyEnvironment.SANDBOX);
      keys.evict(keyRef);
      SignerSubkeys subkeys = keys.subkeys(keyRef);

      assertThat(subkeys.trailHmac()).hasSize(32);
      try (Connection connection =
              DriverManager.getConnection(
                  roleEnvironment.getRequiredProperty("okei.keystore.datasource.url"),
                  roleEnvironment.getRequiredProperty("okei.keystore.datasource.username"),
                  roleEnvironment.getRequiredProperty("okei.keystore.datasource.password"));
          java.sql.PreparedStatement statement =
              connection.prepareStatement(
                  "SELECT account_id, environment, octet_length(wrapped_key) FROM signer_key"
                      + " WHERE key_ref = ?")) {
        statement.setObject(1, keyRef);
        try (ResultSet result = statement.executeQuery()) {
          assertThat(result.next()).isTrue();
          assertThat(result.getObject(1, UUID.class)).isEqualTo(account);
          assertThat(result.getString(2)).isEqualTo("sandbox");
          assertThat(result.getInt(3)).isEqualTo(60);
        }
      }
    }
  }

  /**
   * Com o perfil {@code worker} junto do {@code local}, o ciclo vai até a destruição: a chave é
   * criada e aberta, destruída com as três lápides (WORM local, {@code signer_key_tombstone} pelo
   * {@code app_worker} e {@code tombstone_log}), deixa de abrir (e com ela o HMAC da trilha e a
   * cifra de campo e de imagem), a reescrita diária roda pelo {@code ks_maintainer} e o verificador
   * não aponta a chave nos itens 1, 2 e 4. O gancho da destruição é o do evento da trilha e o item
   * 3 está ligado: sem o resolvedor do signatário, que chega com o módulo de envelopes, a
   * destruição grava só a lápide, e o item 3 aponta a lápide sem evento.
   */
  @Nested
  @ActiveProfiles("worker")
  @org.springframework.test.context.TestPropertySource(
      properties = {"okei.jobs.poll-interval=1h", "okei.outbound.allow-loopback=true"})
  class DestructionWithTheWorkerRole {

    @Autowired private KeyService keys;
    @Autowired private io.github.okeimind.privacy.KeyDestruction destruction;
    @Autowired private io.github.okeimind.privacy.internal.keys.KeystoreRewrite rewrite;
    @Autowired private io.github.okeimind.privacy.DestructionVerifier verifier;
    @Autowired private io.github.okeimind.privacy.KeyDestructionHook hook;
    @Autowired private io.github.okeimind.privacy.crypto.TrailHmac trailHmac;
    @Autowired private io.github.okeimind.privacy.crypto.FieldCrypto fieldCrypto;
    @Autowired private io.github.okeimind.privacy.crypto.ImageCrypto imageCrypto;
    @Autowired private Environment roleEnvironment;

    @Test
    void createsOpensDestroysRewritesAndVerifiesInTheComposeEnvironment() throws Exception {
      assertThat(roleEnvironment.getActiveProfiles()).containsExactly("local", "worker");
      assertThat(hook).isInstanceOf(io.github.okeimind.audit.internal.KeyDestroyedEventHook.class);
      UUID account = UUID.randomUUID();
      UUID keyRef = keys.create(account, KeyEnvironment.SANDBOX);
      assertThat(keys.subkeys(keyRef)).isNotNull();
      io.github.okeimind.privacy.crypto.FieldBinding field =
          new io.github.okeimind.privacy.crypto.FieldBinding(
              KeyEnvironment.SANDBOX,
              UUID.randomUUID(),
              account,
              keyRef,
              "signer",
              "phone_enc",
              UUID.randomUUID());
      io.github.okeimind.privacy.crypto.ImageBinding image =
          new io.github.okeimind.privacy.crypto.ImageBinding(
              KeyEnvironment.SANDBOX, field.organizationId(), account, keyRef, UUID.randomUUID());
      String phone = "+5500900003333";
      byte[] picture = phone.repeat(8).getBytes(java.nio.charset.StandardCharsets.UTF_8);
      String hmac = trailHmac.hmac(keyRef, phone);
      byte[] sealed = fieldCrypto.encrypt(field, phone);
      byte[] sealedPicture = imageCrypto.encrypt(image, picture);
      assertThat(hmac).hasSize(64);
      assertThat(fieldCrypto.decrypt(field, sealed)).isEqualTo(phone);
      assertThat(imageCrypto.decrypt(image, sealedPicture)).isEqualTo(picture);

      io.github.okeimind.privacy.DestructionReport report =
          destruction.destroy(
              keyRef,
              KeyEnvironment.SANDBOX,
              io.github.okeimind.privacy.DestructionReason.RETENTION,
              clock.instant(),
              io.github.okeimind.privacy.DestructionActor.platform());

      assertThat(report.wormWritten()).isTrue();
      assertThat(report.mainInserted()).isTrue();
      assertThat(report.keyDeleted()).isTrue();
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> keys.subkeys(keyRef))
          .isInstanceOf(io.github.okeimind.privacy.SignerKeyNotFoundException.class);
      for (org.assertj.core.api.ThrowableAssert.ThrowingCallable operation :
          java.util.List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
              () -> trailHmac.hmac(keyRef, phone),
              () -> trailHmac.matches(keyRef, phone, hmac),
              () -> fieldCrypto.decrypt(field, sealed),
              () -> fieldCrypto.encrypt(field, phone),
              () -> imageCrypto.decrypt(image, sealedPicture),
              () -> imageCrypto.encrypt(image, picture))) {
        org.assertj.core.api.Assertions.assertThatThrownBy(operation)
            .isInstanceOf(io.github.okeimind.privacy.crypto.SignerKeyUnavailableException.class);
      }
      io.github.okeimind.privacy.internal.keys.KeystoreRewrite.Round round = rewrite.rewriteNow();
      assertThat(round.partitions()).hasSize(16);
      assertThat(round.allRewritten()).isTrue();
      assertThat(round.findings()).isEmpty();
      io.github.okeimind.privacy.DestructionVerifier.Report verified = verifier.verify();
      assertThat(report.signerKnown()).isFalse();
      for (io.github.okeimind.privacy.DestructionVerifier.Alert alert :
          io.github.okeimind.privacy.DestructionVerifier.Alert.values()) {
        if (alert
            == io.github.okeimind.privacy.DestructionVerifier.Alert.KEY_DESTRUCTION_INCOMPLETE) {
          assertThat(verified.of(alert)).as("lápide sem evento").contains(keyRef);
        } else {
          assertThat(verified.of(alert)).as(alert.value()).doesNotContain(keyRef);
        }
      }
    }
  }

  /**
   * Com o perfil {@code worker} junto do {@code local}, um ciclo de checkpoint no {@code sandbox}:
   * um evento novo pelo {@code append} real, a rodada com a TSA do Compose e a WORM local, e a
   * linha do banco, lida pelo {@code app_worker}, apontando a chave da WORM com uma versão só. Se o
   * último checkpoint do {@code sandbox} tem menos de 5 minutos (outra execução recente), a rodada
   * espera o agrupamento e o teste confere o último gravado. Por fim, a verificação completa do
   * {@code sandbox} contra a WORM local, com o carimbo conferido contra a âncora do Compose.
   */
  @Nested
  @ActiveProfiles("worker")
  @org.springframework.test.context.TestPropertySource(
      properties = {"okei.jobs.poll-interval=1h", "okei.outbound.allow-loopback=true"})
  class AnchorWithTheWorkerRole {

    @Autowired private io.github.okeimind.audit.anchor.Checkpointer checkpointer;
    @Autowired private io.github.okeimind.tenancy.TenantContext tenants;
    @Autowired private io.github.okeimind.audit.AuditTrail trail;
    @Autowired private io.github.okeimind.shared.WormPort worm;
    @Autowired private io.github.okeimind.shared.StoredTimestampCheck storedStamps;
    @Autowired private DataSource workerDataSource;
    @Autowired private Environment roleEnvironment;
    @Autowired private Clock roleClock;

    @Test
    void writesASandboxCheckpointWithTheComposeTsaAndTheLocalWorm() throws Exception {
      assertThat(roleEnvironment.getActiveProfiles()).containsExactly("local", "worker");
      Path wormDirectory =
          io.github.okeimind.shared.adapters.worm.LocalWormAutoConfiguration.directory(
              roleEnvironment.getRequiredProperty(
                  io.github.okeimind.shared.adapters.worm.LocalWormAutoConfiguration.PROPERTY));
      assertThat(wormDirectory).isEqualTo(LOCAL_DIR.resolve("worm"));
      forgetCheckpointsOfAnOlderDatabase(wormDirectory);
      UUID organization = UUID.randomUUID();
      UUID account = UUID.randomUUID();
      try (Connection admin =
          java.sql.DriverManager.getConnection(
              roleEnvironment.getRequiredProperty("spring.datasource.url"),
              roleEnvironment.getRequiredProperty("spring.flyway.user"),
              roleEnvironment.getRequiredProperty("spring.flyway.password"))) {
        io.github.okeimind.db.TenantFixtures.createOrganization(
            admin, organization, "anchor", roleClock.instant());
        io.github.okeimind.db.TenantFixtures.createAccount(
            admin, account, organization, "sandbox", "anchor", roleClock.instant());
      }
      io.github.okeimind.tenancy.TenantScope scope =
          io.github.okeimind.tenancy.TenantScope.account("sandbox", organization, account);
      io.github.okeimind.audit.AuditScope chain =
          io.github.okeimind.audit.AuditScope.account(account);
      tenants.run(scope, status -> trail.startChain(chain));
      tenants.call(
          scope,
          status ->
              io.github.okeimind.audit.ActorContext.call(
                  io.github.okeimind.audit.AuditActor.operator(UUID.randomUUID()),
                  () ->
                      trail.append(
                          chain,
                          "account.updated",
                          java.util.Map.of("changed_fields", java.util.List.of("name")))));

      io.github.okeimind.audit.anchor.Checkpointer.Round round = checkpointer.run("sandbox");

      assertThat(round.outcome())
          .isIn(
              io.github.okeimind.audit.anchor.Checkpointer.Outcome.WRITTEN,
              io.github.okeimind.audit.anchor.Checkpointer.Outcome.IDLE);
      long id;
      String key;
      String version;
      java.time.Instant createdAt;
      try (Connection connection = workerDataSource.getConnection();
          Statement statement = connection.createStatement();
          ResultSet row =
              statement.executeQuery(
                  "SELECT id, worm_key, worm_version_id, created_at FROM public.audit_checkpoint"
                      + " WHERE environment = 'sandbox' ORDER BY id DESC LIMIT 1")) {
        assertThat(row.next()).as("último checkpoint do sandbox").isTrue();
        id = row.getLong(1);
        key = row.getString(2);
        version = row.getString(3);
        createdAt = row.getTimestamp(4).toInstant();
      }
      if (round.outcome() == io.github.okeimind.audit.anchor.Checkpointer.Outcome.WRITTEN) {
        assertThat(round.written().id()).isEqualTo(id);
        assertThat(round.written().leaves())
            .extracting(leaf -> leaf.leaf().scope())
            .contains(chain);
      } else {
        assertThat(java.time.Duration.between(createdAt, roleClock.instant()))
            .isLessThan(io.github.okeimind.audit.anchor.Checkpointer.BATCH_INTERVAL);
      }
      assertThat(key).isEqualTo(String.format("checkpoints/sandbox/%020d", id));
      assertThat(worm.versions(key)).containsExactly(version);
      assertThat(worm.read(key, version)).isPresent();

      // Verificação completa do sandbox contra a WORM local, com a conexão administrativa
      try (Connection admin =
          java.sql.DriverManager.getConnection(
              roleEnvironment.getRequiredProperty("spring.datasource.url"),
              roleEnvironment.getRequiredProperty("spring.flyway.user"),
              roleEnvironment.getRequiredProperty("spring.flyway.password"))) {
        admin.setAutoCommit(false);
        admin.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        admin.setReadOnly(true);
        try {
          io.github.okeimind.audit.verify.VerificationReport report =
              io.github.okeimind.audit.anchor.WormVerifier.over(
                      admin,
                      worm,
                      storedStamps,
                      io.github.okeimind.shared.WormCompliance.from(roleEnvironment),
                      io.github.okeimind.audit.verify.VerifierOptions.defaults(),
                      roleClock)
                  .verify("sandbox", io.github.okeimind.audit.verify.ScopeSelection.all());
          assertThat(report.mode())
              .isEqualTo(io.github.okeimind.audit.verify.VerificationReport.Mode.WITH_WORM);
          assertThat(report.stampSignatureChecked()).isTrue();
          assertThat(report.checkpointFindings()).as("checkpoints contra a WORM local").isEmpty();
        } finally {
          admin.rollback();
        }
      }
    }

    /**
     * A WORM local fica fora do Compose e sobrevive ao {@code down -v}. Com o banco novo (nenhum
     * checkpoint nem parada), os checkpoints que a WORM ainda tem são de um banco anterior: o teste
     * os apaga, para a rodada não parar com {@code checkpoints_missing}. Com o banco que já tem
     * checkpoint, a WORM fica como está.
     */
    private void forgetCheckpointsOfAnOlderDatabase(Path wormDirectory) throws Exception {
      try (Connection connection = workerDataSource.getConnection();
          Statement statement = connection.createStatement();
          ResultSet row =
              statement.executeQuery(
                  "SELECT (SELECT count(*) FROM public.audit_checkpoint)"
                      + " + (SELECT count(*) FROM public.audit_anchor_halt)")) {
        row.next();
        if (row.getLong(1) > 0) {
          return;
        }
      }
      Path checkpoints = wormDirectory.resolve("checkpoints");
      if (!Files.exists(checkpoints)) {
        return;
      }
      try (java.util.stream.Stream<Path> files = Files.walk(checkpoints)) {
        for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
          Files.delete(file);
        }
      }
    }
  }

  /** Cliente S3 com o endpoint e a região da rota de documentos de produção do perfil local. */
  private S3Client s3() throws SQLException {
    String endpoint;
    String region;
    try (Connection connection = dataSource.getConnection();
        Statement statement = connection.createStatement();
        ResultSet route =
            statement.executeQuery(
                "SELECT endpoint, region FROM public.storage_location"
                    + " WHERE environment = 'production' AND data_class = 'documents'")) {
      assertThat(route.next()).as("rota local de documentos de produção").isTrue();
      endpoint = route.getString(1);
      region = route.getString(2);
    }
    return S3Client.builder()
        .endpointOverride(URI.create(endpoint))
        .region(Region.of(region))
        .forcePathStyle(
            environment.getRequiredProperty("okei.storage.s3.path-style-access", Boolean.class))
        .credentialsProvider(
            StaticCredentialsProvider.create(
                AwsBasicCredentials.create(
                    environment.getRequiredProperty("okei.storage.s3.access-key"),
                    environment.getRequiredProperty("okei.storage.s3.secret-key"))))
        .httpClient(UrlConnectionHttpClient.create())
        .build();
  }

  @Test
  void everyEnvironmentAndDataClassHasABucketWithoutVersioning() throws SQLException {
    try (S3Client s3 = s3()) {
      for (String bucket : BUCKETS) {
        s3.headBucket(request -> request.bucket(bucket));
        GetBucketVersioningResponse versioning =
            s3.getBucketVersioning(request -> request.bucket(bucket));
        assertThat(versioning.status()).as(bucket).isNotEqualTo(BucketVersioningStatus.ENABLED);
        assertThat(versioning.status()).as(bucket).isNotEqualTo(BucketVersioningStatus.SUSPENDED);
      }
    }
  }

  /** As rotas do perfil local levam cada combinação ao bucket dela no SeaweedFS do Compose. */
  @Test
  void storagePortWritesEveryCombinationInItsBucket() throws SQLException {
    try (S3Client s3 = s3()) {
      for (StorageEnvironment tenantEnvironment : StorageEnvironment.values()) {
        for (DataClass dataClass : DataClass.values()) {
          String key = "local-environment/" + UUID.randomUUID() + "/original";
          byte[] content = ("objeto " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
          String bucket = "okei-" + tenantEnvironment.value() + "-" + dataClass.value();

          storage.put(tenantEnvironment, dataClass, key, content, "text/plain");
          try {
            assertThat(
                    s3.getObjectAsBytes(request -> request.bucket(bucket).key(key)).asByteArray())
                .as(bucket)
                .isEqualTo(content);
            assertThat(storage.get(tenantEnvironment, dataClass, key)).isEqualTo(content);
          } finally {
            storage.delete(tenantEnvironment, dataClass, key);
          }
        }
      }
    }
  }

  @Test
  void writesAndReadsAnObjectInATestBucket() throws SQLException {
    String bucket = "okei-it-" + UUID.randomUUID();
    String key = "local-environment/" + UUID.randomUUID() + ".txt";
    byte[] content = ("objeto de teste " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
    try (S3Client s3 = s3()) {
      s3.createBucket(request -> request.bucket(bucket));
      try {
        s3.putObject(request -> request.bucket(bucket).key(key), RequestBody.fromBytes(content));

        byte[] read = s3.getObjectAsBytes(request -> request.bucket(bucket).key(key)).asByteArray();

        assertThat(read).isEqualTo(content);
      } finally {
        s3.deleteObject(request -> request.bucket(bucket).key(key));
        s3.deleteBucket(request -> request.bucket(bucket));
      }
    }
  }

  @Test
  void sendsAnEmailThatShowsUpInTheMailpitApi() throws Exception {
    String subject = "Ambiente local " + UUID.randomUUID();
    SimpleMailMessage message = new SimpleMailMessage();
    message.setFrom("okei-local@example.com");
    message.setTo("destinatario@example.com");
    message.setSubject(subject);
    message.setText("Mensagem de teste do ambiente local.");

    mailSender.send(message);

    URI search =
        MAILPIT_API.resolve(
            "search?query="
                + URLEncoder.encode("subject:\"" + subject + "\"", StandardCharsets.UTF_8));
    JsonNode found = null;
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      HttpResponse<String> response =
          http.send(
              HttpRequest.newBuilder(search).GET().build(), HttpResponse.BodyHandlers.ofString());
      assertThat(response.statusCode()).isEqualTo(200);
      JsonNode messages = JsonMapper.shared().readTree(response.body()).path("messages");
      if (!messages.isEmpty()) {
        found = messages.get(0);
        break;
      }
      Thread.sleep(200);
    }

    assertThat(found).as("message in Mailpit").isNotNull();
    assertThat(found.path("Subject").asString()).isEqualTo(subject);
    assertThat(found.path("To").get(0).path("Address").asString())
        .isEqualTo("destinatario@example.com");
  }

  private static X509Certificate certificate(Path file) throws Exception {
    try (InputStream in = Files.newInputStream(file)) {
      return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
    }
  }

  @Test
  void downloadsTheIntermediateCrlFromTheUrlInTheGeneratedMaterial() throws Exception {
    Path pki = LOCAL_DIR.resolve("pki");
    Properties properties = new Properties();
    try (Reader in = Files.newBufferedReader(pki.resolve("pki.properties"))) {
      properties.load(in);
    }
    URI crlBase = URI.create(properties.getProperty("crl.base-url"));
    X509Certificate intermediate = certificate(pki.resolve("intermediate.crt"));

    HttpResponse<byte[]> response =
        http.send(
            HttpRequest.newBuilder(crlBase.resolve("/crl/intermediate.crl")).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().firstValue("Content-Type")).hasValue("application/pkix-crl");
    X509CRL crl =
        (X509CRL)
            CertificateFactory.getInstance("X.509")
                .generateCRL(new ByteArrayInputStream(response.body()));
    assertThat(crl.getIssuerX500Principal()).isEqualTo(intermediate.getSubjectX500Principal());
    crl.verify(intermediate.getPublicKey());
  }

  @Test
  void theTsaAnswersATimestampRequest() throws Exception {
    TimeStampRequest request =
        new TimeStampRequestGenerator()
            .generate(
                TSPAlgorithms.SHA256,
                MessageDigest.getInstance("SHA-256")
                    .digest("ambiente local".getBytes(StandardCharsets.UTF_8)),
                BigInteger.valueOf(System.nanoTime()));

    HttpResponse<byte[]> response =
        http.send(
            HttpRequest.newBuilder(TSA)
                .header("Content-Type", "application/timestamp-query")
                .POST(HttpRequest.BodyPublishers.ofByteArray(request.getEncoded()))
                .build(),
            HttpResponse.BodyHandlers.ofByteArray());

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValue("application/timestamp-reply");
    TimeStampResponse reply = new TimeStampResponse(response.body());
    reply.validate(request);
    assertThat(reply.getStatus()).isEqualTo(PKIStatus.GRANTED);
  }

  @Test
  void theTimestampPortGetsAndChecksATimestampFromTheComposeTsa() throws Exception {
    TsaProperties properties = Binder.get(environment).bind("okei.tsa", TsaProperties.class).get();
    byte[] digest =
        MessageDigest.getInstance("SHA-256")
            .digest("porta do carimbo no ambiente local".getBytes(StandardCharsets.UTF_8));
    try (TsaTimestampAdapter port =
        TsaTimestampAdapter.create(
            properties, clock, new SimpleMeterRegistry(), TestOutbound.localMode().build())) {
      for (TimestampEnvironment tsaEnvironment : TimestampEnvironment.values()) {
        TimestampResult result = port.timestamp(tsaEnvironment, "SHA-256", digest);

        assertThat(result.environment()).isEqualTo(tsaEnvironment);
        assertThat(result.digest()).isEqualTo(digest);
        assertThat(result.policyOid()).isEqualTo("2.999.1.1");
        assertThat(Duration.between(clock.instant(), result.genTime()).abs())
            .isLessThan(Duration.ofMinutes(5));
      }
    }
  }
}
