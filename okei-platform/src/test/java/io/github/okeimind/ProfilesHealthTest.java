package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.audit.verify.AuditVerifier;
import io.github.okeimind.audit.verify.ChainVerifier;
import io.github.okeimind.audit.verify.TrailSource;
import io.github.okeimind.iam.OrganizationCredentials;
import io.github.okeimind.iam.operator.OperatorIdentity;
import io.github.okeimind.iam.operator.Operators;
import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.ops.PhasedJobHandler;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.privacy.InMemoryKms;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.privacy.crypto.FieldCrypto;
import io.github.okeimind.privacy.crypto.ImageCrypto;
import io.github.okeimind.privacy.crypto.TrailHmac;
import io.github.okeimind.privacy.internal.keys.KeystoreDatabase;
import io.github.okeimind.privacy.internal.keys.SignerKeyRepository;
import io.github.okeimind.shared.RoleCatalogDriver;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.TimestampPort;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.outbound.HostLookup;
import io.github.okeimind.shared.outbound.OutboundClients;
import io.github.okeimind.shared.outbound.OutboundHttp;
import io.github.okeimind.shared.outbound.OutboundProperties;
import io.github.okeimind.shared.outbound.TestOutbound;
import io.github.okeimind.shared.pdf.gate.TestPdfGate;
import io.github.okeimind.tenancy.Organizations;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Sobe a aplicação em cada perfil de papel e confere que o health responde UP, que a porta do
 * carimbo do tempo e a saída HTTP existem só nos perfis worker e seal e que o keystore e o {@code
 * KeyService} existem só nos perfis api, worker e seal. Fora do modo local, esses três perfis não
 * sobem sem a configuração do keystore nem sem uma {@code KmsPort}.
 *
 * <p>O servidor escuta só em {@code 127.0.0.1}, e a requisição vai a esse endereço. Com o servidor
 * em todas as interfaces, outro processo ouvindo em {@code 127.0.0.1} na mesma porta recebe a
 * requisição feita a {@code localhost} no macOS.
 */
class ProfilesHealthTest {

  @Nested
  @ActiveProfiles("api")
  @Import(InMemoryKms.class)
  class Api extends HealthCheck {
    Api() {
      super("api");
    }

    @DynamicPropertySource
    static void keystoreAndCursorKey(DynamicPropertyRegistry registry) {
      registerKeystore(registry);
      registerPdfGate(registry);
      registry.add(HmacKeys.CURSOR_KEY, TestCursorKeys::generated);
      registry.add(HmacKeys.BUCKET_KEY, TestCursorKeys::generated);
    }
  }

  /**
   * Fora do modo local, o worker só sobe com uma {@code WormPort} cujos buckets estão em modo
   * compliance e com os beans da âncora e das lápides, que precisam do banco principal. Aqui, a
   * porta é o duplo que reporta compliance, e o banco só responde à conferência do papel.
   */
  @Nested
  @ActiveProfiles("worker")
  @Import({
    InMemoryKms.class,
    TestOutbound.FixedLookup.class,
    io.github.okeimind.shared.adapters.worm.CompliantWormConfiguration.class
  })
  class Worker extends HealthCheck {
    Worker() {
      super("worker");
    }

    @DynamicPropertySource
    static void tsaAndKeystore(DynamicPropertyRegistry registry) {
      registerTsa(registry);
      registerKeystore(registry);
      registry.add("okei.worm.minimum-retention", () -> "P3650D");
      registerUnusedDatabase(registry);
    }
  }

  @Nested
  @ActiveProfiles("seal")
  @Import({InMemoryKms.class, TestOutbound.FixedLookup.class})
  class Seal extends HealthCheck {
    Seal() {
      super("seal");
    }

    @DynamicPropertySource
    static void tsaAndKeystore(DynamicPropertyRegistry registry) {
      registerTsa(registry);
      registerKeystore(registry);
      registerPdfGate(registry);
    }
  }

  private static final String RATE_LIMIT_PACKAGE = "io.github.okeimind.api.ratelimit";

  /** Perfis em que a porta do carimbo do tempo existe. */
  private static final Set<String> WITH_TIMESTAMP_PORT = Set.of("worker", "seal");

  /** Perfis com egress para webhooks ou para a TSA. Lista fixa. */
  private static final Set<String> WITH_OUTBOUND = Set.of("worker", "seal");

  /** Perfis em que o keystore e o {@link KeyService} existem. Lista fixa. */
  private static final Set<String> WITH_KEYSTORE = Set.of("api", "worker", "seal");

  /**
   * Keystore de mentira, que só responde à conferência do papel da subida. O health não olha o
   * keystore.
   */
  static void registerKeystore(DynamicPropertyRegistry registry) {
    for (String property : KeystoreTestSupport.UNUSED_KEYSTORE) {
      int equals = property.indexOf('=');
      registry.add(property.substring(0, equals), () -> property.substring(equals + 1));
    }
  }

  /** A porta do PDF, obrigatória nos papéis api, seal e validator. */
  static void registerPdfGate(DynamicPropertyRegistry registry) {
    TestPdfGate.register((name, value) -> registry.add(name, () -> value));
  }

  /**
   * Banco principal de mentira, que só responde à conferência do papel da subida, sem Flyway e fora
   * do health; nenhuma tarefa roda no teste.
   */
  static void registerUnusedDatabase(DynamicPropertyRegistry registry) {
    registry.add("spring.autoconfigure.exclude", () -> "");
    registry.add("spring.datasource.url", () -> RoleCatalogDriver.PREFIX + "unused");
    registry.add("spring.datasource.driver-class-name", RoleCatalogDriver.class::getName);
    registry.add("okei.database.migration-role", () -> "okei_admin");
    registry.add("spring.datasource.username", () -> "app_worker");
    registry.add("spring.datasource.password", () -> "unused");
    registry.add("spring.flyway.enabled", () -> "false");
    registry.add("okei.jobs.poll-interval", () -> "1h");
    registry.add("okei.keystore.maintenance.username", () -> "ks_maintainer");
    registry.add("okei.keystore.maintenance.password", () -> "unused");
    registry.add("management.health.db.enabled", () -> "false");
  }

  // Falha fechada fora do modo local

  private static SpringApplicationBuilder roleApplication(String profile) {
    return new SpringApplicationBuilder(OkeiApplication.class)
        .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .profiles(profile)
        .web(WebApplicationType.NONE)
        .initializers(TestOutbound.fixedLookup())
        .properties(TestCursorKeys.property())
        .properties(HmacKeys.BUCKET_KEY + "=" + TestCursorKeys.generated())
        .properties(TestPdfGate.properties())
        .properties(
            "okei.tsa.production.url=https://" + TestOutbound.PUBLIC_HOST + "/tsa",
            "okei.tsa.production.trust-anchors=" + anchorPem());
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal"})
  void roleThatUsesTheKeystoreDoesNotStartWithoutItsConfiguration(String profile) {
    SpringApplicationBuilder application =
        roleApplication(profile).initializers(KeystoreTestSupport.inMemoryKms());

    assertThatThrownBy(() -> application.run().close())
        .rootCause()
        .hasMessage(
            "okei.keystore.datasource.url is required in the api, worker and seal profiles");
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal"})
  void roleThatUsesTheKeystoreDoesNotStartWithoutAnyKmsPort(String profile) {
    SpringApplicationBuilder application =
        roleApplication(profile).properties(KeystoreTestSupport.UNUSED_KEYSTORE);

    assertThatThrownBy(() -> application.run().close())
        .rootCause()
        .hasMessageContaining("No KmsPort is configured");
  }

  @Test
  void cryptoLimitsComeFromTheProperties() {
    SpringApplicationBuilder application =
        roleApplication("api")
            .initializers(KeystoreTestSupport.inMemoryKms())
            .properties(KeystoreTestSupport.UNUSED_KEYSTORE)
            .properties("okei.crypto.field.max-size=1KB", "okei.crypto.image.max-size=2MB");

    try (var context = application.run()) {
      assertThat(context.getBean(FieldCrypto.class).maxBytes()).isEqualTo(1024);
      assertThat(context.getBean(ImageCrypto.class).maxBytes()).isEqualTo(2 * 1024 * 1024);
    }
  }

  @Test
  void cryptoLimitOfExactlyOneGibibyteStartsAndOneByteMoreDoesNot() {
    SpringApplicationBuilder atCeiling =
        roleApplication("api")
            .initializers(KeystoreTestSupport.inMemoryKms())
            .properties(KeystoreTestSupport.UNUSED_KEYSTORE)
            .properties("okei.crypto.image.max-size=1GB", "okei.crypto.field.max-size=1GB");
    try (var context = atCeiling.run()) {
      assertThat(context.getBean(ImageCrypto.class).maxBytes()).isEqualTo(1 << 30);
      assertThat(context.getBean(FieldCrypto.class).maxBytes()).isEqualTo(1 << 30);
    }

    SpringApplicationBuilder above =
        roleApplication("api")
            .initializers(KeystoreTestSupport.inMemoryKms())
            .properties(KeystoreTestSupport.UNUSED_KEYSTORE)
            .properties("okei.crypto.field.max-size=1073741825B");
    assertThatThrownBy(() -> above.run().close())
        .rootCause()
        .hasMessage("okei.crypto.field.max-size must be between 1 byte and 1 GiB");
  }

  @Test
  void cryptoLimitOutOfRangeDoesNotStart() {
    SpringApplicationBuilder application =
        roleApplication("api")
            .initializers(KeystoreTestSupport.inMemoryKms())
            .properties(KeystoreTestSupport.UNUSED_KEYSTORE)
            .properties("okei.crypto.image.max-size=0B");

    assertThatThrownBy(() -> application.run().close())
        .rootCause()
        .hasMessage("okei.crypto.image.max-size must be between 1 byte and 1 GiB");
  }

  @Test
  void keystorePointingToTheMainDatabaseDoesNotStart() {
    SpringApplicationBuilder application =
        roleApplication("api")
            .initializers(KeystoreTestSupport.inMemoryKms())
            .properties(KeystoreTestSupport.UNUSED_KEYSTORE)
            .properties("spring.datasource.url=" + KeystoreTestSupport.UNUSED_KEYSTORE_URL);

    assertThatThrownBy(() -> application.run().close())
        .rootCause()
        .hasMessageContaining("must point to the keystore, not to the main database");
  }

  /**
   * Fora de local e teste, os perfis worker e seal só sobem com a TSA configurada: URL https
   * pública (um endereço de documentação, sem tráfego) e uma âncora em PEM gerada no teste.
   */
  static void registerTsa(DynamicPropertyRegistry registry) {
    registry.add("okei.tsa.production.url", () -> "https://" + TestOutbound.PUBLIC_HOST + "/tsa");
    registry.add("okei.tsa.production.trust-anchors", ProfilesHealthTest::anchorPem);
  }

  private static String anchorPem() {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      KeyPair keys = generator.generateKeyPair();
      X500Name name = new X500Name("CN=Ancora TESTE");
      Instant start = Instant.parse("2026-01-01T00:00:00Z");
      X509Certificate certificate =
          new JcaX509CertificateConverter()
              .getCertificate(
                  new JcaX509v3CertificateBuilder(
                          name,
                          BigInteger.ONE,
                          Date.from(start),
                          Date.from(start.plus(Duration.ofDays(3650))),
                          name,
                          keys.getPublic())
                      .build(
                          new JcaContentSignerBuilder("SHA256withRSA").build(keys.getPrivate())));
      Path file = Files.createTempFile("okei-anchor", ".pem");
      file.toFile().deleteOnExit();
      Files.writeString(
          file,
          "-----BEGIN CERTIFICATE-----\n"
              + Base64.getMimeEncoder().encodeToString(certificate.getEncoded())
              + "\n-----END CERTIFICATE-----\n");
      return "file:" + file.toAbsolutePath();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Nested
  @ActiveProfiles("validator")
  class Validator extends HealthCheck {
    Validator() {
      super("validator");
    }

    /** Com a WORM do provedor configurada, o validator continua sem a porta e com o health UP. */
    @DynamicPropertySource
    static void wormProvider(DynamicPropertyRegistry registry) {
      registerPdfGate(registry);
      registry.add("okei.worm.provider.endpoint", () -> "https://203.0.113.10");
      registry.add("okei.worm.provider.region", () -> "us-east-1");
      registry.add("okei.worm.provider.access-key", () -> "unused");
      registry.add("okei.worm.provider.secret-key", () -> "unused");
      registry.add("okei.worm.provider.production.bucket", () -> "unused-production");
      registry.add("okei.worm.provider.sandbox.bucket", () -> "unused-sandbox");
      registry.add("okei.worm.provider.write-mode", () -> "conditional");
    }
  }

  @SpringBootTest(
      webEnvironment = WebEnvironment.RANDOM_PORT,
      properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, "server.address=" + HealthCheck.LOOPBACK})
  abstract static class HealthCheck {

    static final String LOOPBACK = "127.0.0.1";

    private final String profile;

    @LocalServerPort private int port;

    @Autowired private Environment environment;

    @Autowired private ApplicationContext context;

    HealthCheck(String profile) {
      this.profile = profile;
    }

    @Test
    void startsWithTheRoleProfile() {
      assertThat(environment.getActiveProfiles()).containsExactly(profile);
      assertThat(environment.getProperty("okei.role")).isEqualTo(profile);
    }

    @Test
    void springSecurityLoggersStayAtInfoOrAbove() {
      SecurityLoggerLevels.assertInfoOrAbove(profile);
    }

    /** Abaixo de WARN, o cliente S3 grava o bucket, a chave e a assinatura das requisições. */
    @Test
    void awsSdkLoggersStayAtWarnOrAbove() {
      assertThat(LoggerFactory.getLogger("software.amazon.awssdk.request").isInfoEnabled())
          .isFalse();
    }

    /**
     * Sem os beans do pacote, o papel não monta mapa de baldes nenhum, nem o dos blocos de IPv6.
     */
    @Test
    void rateLimiterAndItsMapsExistOnlyInTheApiRole() {
      List<String> limiterBeans =
          Arrays.stream(context.getBeanDefinitionNames())
              .filter(name -> {
                Class<?> type = context.getType(name);
                return type != null && type.getPackageName().startsWith(RATE_LIMIT_PACKAGE);
              })
              .toList();

      if (profile.equals("api")) {
        assertThat(limiterBeans).contains("publicRouteRateLimiter", "authFailureLimiter");
      } else {
        assertThat(limiterBeans).isEmpty();
      }
    }

    /** Só o {@code worker} declara o prazo da parada do laço da fila. */
    @Test
    void workerHasSixtySecondsToFinishTheClaimedJobs() {
      assertThat(
              context.getEnvironment().getProperty("spring.lifecycle.timeout-per-shutdown-phase"))
          .isEqualTo(profile.equals("worker") ? "60s" : null);
    }

    /** Abaixo de INFO, o cliente SMTP grava o destinatário e o texto de cada mensagem. */
    @Test
    void smtpClientLoggersStayAtWarnOrAbove() {
      assertThat(LoggerFactory.getLogger("org.eclipse.angus.mail.smtp").isInfoEnabled()).isFalse();
    }

    /** Em TRACE, o driver do banco grava o valor de cada parâmetro. */
    @Test
    void databaseDriverLoggersStayAtWarnOrAbove() {
      assertThat(LoggerFactory.getLogger("org.postgresql.core").isInfoEnabled()).isFalse();
    }

    @Test
    void keyServiceAndKeystoreExistOnlyInApiWorkerAndSeal() {
      int expected = WITH_KEYSTORE.contains(profile) ? 1 : 0;
      assertThat(context.getBeanNamesForType(KeyService.class)).hasSize(expected);
      assertThat(context.getBeanNamesForType(SignerKeyRepository.class)).hasSize(expected);
      assertThat(context.getBeanNamesForType(KeystoreDatabase.class)).hasSize(expected);
      assertThat(context.getBeanNamesForType(DataSource.class)).hasSizeLessThanOrEqualTo(1);
      if (!WITH_KEYSTORE.contains(profile)) {
        assertThat(environment.getProperty("okei.keystore.datasource.url")).isNull();
        assertThat(environment.getProperty("okei.keystore.datasource.maximum-pool-size")).isNull();
      }
    }

    /** Fora do modo local, o worker não sobe sem ela; os outros papéis nem a têm. */
    @Test
    void theCheckOfTheMainTriggersExistsOnlyInTheWorker() {
      assertThat(context.getBeanDefinitionNames())
          .filteredOn(name -> {
            Class<?> type = context.getType(name);
            return type != null && type.getName().contains(".ops.internal.guard.MainTriggerGuard");
          })
          .hasSize(profile.equals("worker") ? 3 : 0);
    }

    @Test
    void trailHmacAndFieldAndImageCryptoExistOnlyInApiWorkerAndSeal() {
      int expected = WITH_KEYSTORE.contains(profile) ? 1 : 0;
      assertThat(context.getBeanNamesForType(TrailHmac.class)).hasSize(expected);
      assertThat(context.getBeanNamesForType(FieldCrypto.class)).hasSize(expected);
      assertThat(context.getBeanNamesForType(ImageCrypto.class)).hasSize(expected);
      if (expected == 1) {
        assertThat(context.getBean(FieldCrypto.class).maxBytes()).isEqualTo(64 * 1024);
        assertThat(context.getBean(ImageCrypto.class).maxBytes()).isEqualTo(20 * 1024 * 1024);
      } else {
        assertThat(environment.getProperty("okei.crypto.field.max-size")).isNull();
      }
    }

    /**
     * A ferramenta de operação não existe nos perfis de papel: nenhum bean de {@code ops.cli}, da
     * identidade e do cadastro de operadores, da escrita de organização nem da emissão de
     * credencial de organização, e nenhuma fonte de propriedade com o usuário {@code app_ops} ou
     * com a senha dele.
     */
    @Test
    void opsToolBeansAndTheOpsDatabaseUserAreAbsent() {
      for (Class<?> type :
          List.of(
              OperatorIdentity.class,
              Operators.class,
              Organizations.class,
              OrganizationCredentials.class)) {
        assertThat(context.getBeanNamesForType(type)).as(type.getName()).isEmpty();
      }
      assertThat(context.getBeanDefinitionNames())
          .noneMatch(name -> {
            Class<?> type = context.getType(name);
            return type != null && type.getName().startsWith("io.github.okeimind.ops.cli.");
          });
      assertThat(environment.getProperty("okei.role")).isEqualTo(profile);
      assertThat(environment.getProperty("OKEI_DB_OPS_PASSWORD")).isNull();
      assertThat(environment.getProperty("spring.datasource.username")).isNotEqualTo("app_ops");
      List<String> withTheOpsUser = new ArrayList<>();
      for (PropertySource<?> source :
          ((ConfigurableEnvironment) environment).getPropertySources()) {
        if (source instanceof EnumerablePropertySource<?> names) {
          for (String name : names.getPropertyNames()) {
            if ("app_ops".equals(String.valueOf(names.getProperty(name)))) {
              withTheOpsUser.add(source.getName() + " " + name);
            }
          }
        }
      }
      assertThat(withTheOpsUser).isEmpty();
    }

    @Test
    void timestampPortExistsOnlyInWorkerAndSeal() {
      assertThat(context.getBeanNamesForType(TimestampPort.class))
          .hasSize(WITH_TIMESTAMP_PORT.contains(profile) ? 1 : 0);
    }

    /**
     * Sem egress, o papel não tem cliente de saída, consulta de nomes nem as propriedades deles.
     */
    @Test
    void outboundClientAndNameLookupExistOnlyInWorkerAndSeal() {
      int expected = WITH_OUTBOUND.contains(profile) ? 1 : 0;
      assertThat(context.getBeanNamesForType(OutboundClients.class)).hasSize(expected);
      assertThat(context.getBeanNamesForType(HostLookup.class)).hasSize(expected);
      assertThat(context.getBeanNamesForType(OutboundProperties.class)).hasSize(expected);
      assertThat(context.getBeanNamesForType(OutboundHttp.class))
          .hasSize(profile.equals("worker") ? 1 : 0);
    }

    /** Só o worker deste teste tem a porta da WORM; o validator a recusa mesmo configurada. */
    @Test
    void wormPortExistsOnlyInTheWorkerOfThisTest() {
      assertThat(context.getBeanNamesForType(WormPort.class))
          .hasSize(profile.equals("worker") ? 1 : 0);
    }

    /**
     * O {@code worker} deste teste não tem servidor de e-mail nem fonte de conteúdo: ele avisa que
     * o tratador do envio falta, e o gauge fica em 0. Os outros papéis não têm nada do envio.
     */
    @Test
    void notificationSendExistsOnlyInTheWorker() {
      assertThat(context.getBeanNamesForType(NotificationPort.class)).isEmpty();
      assertThat(context.getBeanDefinitionNames())
          .filteredOn(name -> name.equals("sendHandlerStatus"))
          .hasSize(profile.equals("worker") ? 1 : 0);
      var gauge =
          context
              .getBean(MeterRegistry.class)
              .find("okei.notifications.handler.registered")
              .gauge();
      if (profile.equals("worker")) {
        assertThat(gauge).isNotNull();
        assertThat(gauge.value()).isZero();
      } else {
        assertThat(gauge).isNull();
      }
    }

    /**
     * O {@code JobRunner}, onde fica o modo de três fases, só existe no worker. A recusa do
     * tratador de três fases nos outros perfis com banco está no {@code JobPhasesContractTest}.
     */
    @Test
    void jobRunnerExistsOnlyInTheWorker() {
      assertThat(context.getBeanNamesForType(JobRunner.class))
          .hasSize(profile.equals("worker") ? 1 : 0);
      assertThat(context.getBeanNamesForType(PhasedJobHandler.class)).isEmpty();
    }

    /**
     * O verificador da trilha não é bean em nenhum perfil: não abre conexão própria nem roda no
     * caminho de requisição. Quem verifica entrega a conexão, administrativa ou com o contexto de
     * uma conta.
     */
    @Test
    void auditVerifierIsNotABeanInAnyRole() {
      assertThat(context.getBeanNamesForType(AuditVerifier.class)).isEmpty();
      assertThat(context.getBeanNamesForType(ChainVerifier.class)).isEmpty();
      assertThat(context.getBeanNamesForType(TrailSource.class)).isEmpty();
      assertThat(context.getBeanNamesForType(io.github.okeimind.audit.anchor.WormVerifier.class))
          .isEmpty();
    }

    /**
     * As métricas dos controles periódicos de segurança só existem no worker. Nenhum instante de
     * conclusão existe sem conclusão, com o banco e o keystore fora do ar como aqui, nem a série
     * dos desvios dos gatilhos, que com 0 diria que a conferência passou.
     */
    @Test
    void securityControlMetersExistOnlyInTheWorker() {
      List<String> meters =
          context.getBean(MeterRegistry.class).getMeters().stream()
              .map(meter -> meter.getId().getName())
              .toList();
      List<String> controls =
          List.of(
              "okei.anchor.halted",
              "okei.security.control.clock.anomaly",
              "okei.keystore.rewrite.overdue.flag",
              "okei.keystore.wal.cycle.overdue.flag",
              "okei.privacy.destruction.verifier.findings",
              "okei.main.trigger.guard.failures");
      if (profile.equals("worker")) {
        assertThat(meters).containsAll(controls);
      } else {
        assertThat(meters).doesNotContainAnyElementsOf(controls);
      }
      assertThat(meters)
          .noneMatch(name -> name.endsWith(".last.success"))
          .doesNotContain("okei.main.trigger.guard.findings");
    }

    @Test
    void healthIsUp() throws Exception {
      try (HttpClient client = HttpClient.newHttpClient()) {
        HttpRequest request =
            HttpRequest.newBuilder(
                    URI.create("http://" + LOOPBACK + ":" + port + "/actuator/health"))
                .GET()
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
            .as("body %s, headers %s", response.body(), response.headers().map())
            .isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
      }
    }
  }
}
