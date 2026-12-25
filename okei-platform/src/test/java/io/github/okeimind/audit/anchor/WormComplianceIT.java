package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.WorkerStartupConfiguration;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.CheckpointFinding;
import io.github.okeimind.audit.verify.Reason;
import io.github.okeimind.audit.verify.VerificationReport;
import io.github.okeimind.privacy.KeyDestruction;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.privacy.TombstoneUnion;
import io.github.okeimind.shared.SharedConfiguration;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.WormBucketLock;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormException;
import io.github.okeimind.shared.WormLockMode;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.WormRetention;
import io.github.okeimind.shared.adapters.worm.LocalWormAdapter;
import io.github.okeimind.shared.adapters.worm.LocalWormAutoConfiguration;
import io.github.okeimind.shared.adapters.worm.SeaweedFs;
import io.github.okeimind.shared.adapters.worm.SimulatedS3;
import io.github.okeimind.shared.adapters.worm.SimulatedWorm;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import io.github.okeimind.shared.outbound.TestOutbound;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.context.support.GenericApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Modo compliance da WORM, na subida do {@code worker} e na leitura.
 *
 * <p>Subida: a aplicação inteira no perfil {@code worker}, fora do modo local, com a TSA e o
 * keystore configurados. Sem {@link WormPort}, não sobe, e a mensagem nomeia as propriedades do
 * bucket de cada ambiente sem trazer valor, para o teste não passar verde por outra recusa. Com o
 * duplo que reporta compliance nos dois buckets, sobe (controle). Basta um bucket sem bloqueio, em
 * governance ou com retenção curta, em qualquer dos dois ambientes, para recusar, com o ambiente na
 * mensagem. No modo local, o adaptador local continua atendendo. A recusa vale também quando {@code
 * spring.autoconfigure.exclude}, na linha de comando, tira a configuração automática da WORM, da
 * TSA, da âncora, das lápides ou do que elas e a conferência dos gatilhos precisam.
 *
 * <p>O adaptador do provedor passa pelos mesmos estados sobre o servidor S3 simulado e sobre o
 * SeaweedFS do Compose, na subida e na leitura.
 *
 * <p>Leitura: a verificação completa e a conferência diária leem a retenção de cada versão e
 * reprovam, ou alertam, fora do modo compliance ou com retenção que acaba antes do prazo.
 */
@Testcontainers
class WormComplianceIT {

  @Container
  private static final PostgreSQLContainer POSTGRES =
      io.github.okeimind.db.MigratedPostgres.newContainer();

  private static final Duration TEN_YEARS = Duration.ofDays(3650);

  /** Valor de propriedade de bucket que não pode aparecer em mensagem nenhuma. */
  private static final String BUCKET_VALUE = "okei-production-anchors-q7x2";

  /** Sem banco e sem o adaptador do provedor. */
  private static final String NO_ADAPTER =
      "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
          + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
          + "io.github.okeimind.shared.adapters.worm.S3WormAutoConfiguration";

  private static AnchorRig rig;

  @BeforeAll
  static void start() throws SQLException {
    rig = AnchorRig.start(POSTGRES);
  }

  @AfterAll
  static void stop() {
    if (rig != null) {
      rig.close();
    }
  }

  // Subida do worker fora do modo local

  private static SpringApplicationBuilder worker(String... properties) {
    AnchorTestPki pki = AnchorTestPki.get();
    return new SpringApplicationBuilder(OkeiApplication.class)
        .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .profiles("worker")
        .web(WebApplicationType.NONE)
        .properties(TestCursorKeys.property())
        .properties(KeystoreTestSupport.UNUSED_KEYSTORE)
        .initializers(KeystoreTestSupport.inMemoryKms())
        .initializers(TestOutbound.fixedLookup())
        .properties(
            "okei.tsa.production.url=https://" + TestOutbound.PUBLIC_HOST + "/tsa",
            "okei.tsa.production.trust-anchors=" + pki.anchorOf(pki.production),
            "spring.task.scheduling.pool.size=1")
        .properties(properties);
  }

  /**
   * Argumentos de linha de comando com o banco principal do teste. Valem sobre o {@code
   * application.yml}, que desliga o DataSource. As classes dadas ficam excluídas.
   */
  private static String[] withDatabase(String... excluded) throws SQLException {
    return new String[] {
      "--spring.autoconfigure.exclude=" + String.join(",", excluded),
      "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
      "--spring.datasource.username=app_worker",
      "--okei.database.migration-role=" + POSTGRES.getUsername(),
      "--spring.datasource.password=" + rig.db.database.passwordOf("app_worker"),
      "--spring.flyway.enabled=false",
      "--okei.jobs.poll-interval=1h",
      "--okei.keystore.maintenance.username=ks_maintainer",
      "--okei.keystore.maintenance.password=unused"
    };
  }

  /** A recusa da subida: a causa mais funda da falha, ou ela mesma quando não tem causa. */
  private static Throwable refusal(SpringApplicationBuilder application, String... arguments) {
    Throwable failure = null;
    try {
      application.run(arguments).close();
    } catch (RuntimeException e) {
      failure = e;
    }
    assertThat(failure).as("the worker must not start").isNotNull();
    Throwable root = failure;
    while (root.getCause() != null) {
      root = root.getCause();
    }
    return root;
  }

  private static SpringApplicationBuilder withWorm(
      SpringApplicationBuilder builder, WormPort worm) {
    return builder.initializers(
        context -> ((GenericApplicationContext) context).registerBean(WormPort.class, () -> worm));
  }

  @Test
  void workerWithoutWormPortOutsideTheLocalModeDoesNotStartAndNamesTheMissingProperties() {
    SpringApplicationBuilder application = worker("okei.worm.minimum-retention=P3650D");

    assertThat(refusal(application))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("needs a WormPort outside the local mode")
        .hasMessageContaining("okei.worm.provider.production.bucket")
        .hasMessageContaining("okei.worm.provider.sandbox.bucket")
        .hasMessageNotContaining(TestOutbound.PUBLIC_HOST)
        .hasMessageNotContaining("P3650D");
  }

  @Test
  void workerWithOneBucketPropertyAndNoAdapterNamesOnlyTheOtherAndNoValue() {
    SpringApplicationBuilder application =
        worker(
            "okei.worm.minimum-retention=P3650D",
            "okei.worm.provider.production.bucket=" + BUCKET_VALUE);

    assertThat(refusal(application, "--spring.autoconfigure.exclude=" + NO_ADAPTER))
        .hasMessageContaining("okei.worm.provider.sandbox.bucket")
        .hasMessageNotContaining("okei.worm.provider.production.bucket")
        .hasMessageNotContaining(BUCKET_VALUE);
  }

  /**
   * Controle: com o duplo em compliance nos dois buckets e o banco principal do teste (papel {@code
   * app_worker}, migrações já aplicadas), o {@code worker} sobe com o job da âncora e a conferência
   * diária.
   */
  @Test
  void workerWithTheCompliantDoubleStartsWithTheJobAndTheConference() throws SQLException {
    SpringApplicationBuilder application =
        withWorm(worker("okei.worm.minimum-retention=P3650D"), new VersionAppendingWorm());

    try (ConfigurableApplicationContext context = application.run(withDatabase())) {
      assertThat(context.getBeansOfType(WormPort.class)).hasSize(1);
      assertThat(context.getBeansOfType(KeyDestruction.class)).hasSize(1);
      assertThat(context.getBeansOfType(TombstoneUnion.class)).hasSize(1);
      assertThat(context.getBeansOfType(AnchorJob.class)).hasSize(1);
      assertThat(context.getBeansOfType(AnchorConferenceJob.class)).hasSize(1);
      assertThat(context.isRunning()).isTrue();
    }
  }

  // Exclusão da configuração automática pela linha de comando

  static Stream<Arguments> excludedClasses() {
    String anchor = "AnchorJob, AnchorConferenceJob";
    String destruction = "KeyDestruction, TombstoneUnion, DestructionVerifier";
    String schedules = "KeyMaintenanceSchedules";
    String triggers = "MainTriggerGuardJob";
    return Stream.of(
        Arguments.of(
            "io.github.okeimind.shared.adapters.worm.S3WormAutoConfiguration",
            "needs a WormPort outside the local mode"),
        Arguments.of(
            "io.github.okeimind.shared.adapters.tsa.TsaAutoConfiguration",
            "needs TimestampPort outside the local mode"),
        Arguments.of(
            "io.github.okeimind.audit.anchor.AnchorAutoConfiguration",
            "needs " + anchor + " outside the local mode"),
        Arguments.of(
            "io.github.okeimind.privacy.internal.keys.DestructionAutoConfiguration",
            "needs " + destruction + " outside the local mode"),
        Arguments.of(
            "io.github.okeimind.privacy.internal.keys.KeyMaintenanceAutoConfiguration",
            "needs " + schedules + " outside the local mode"),
        Arguments.of(
            "io.github.okeimind.ops.internal.jobs.JobsAutoConfiguration",
            "needs " + String.join(", ", anchor, schedules, triggers) + " outside the local mode"),
        Arguments.of(
            "io.github.okeimind.ops.internal.jobs.JobsBackgroundAutoConfiguration",
            "needs " + String.join(", ", anchor, schedules, triggers) + " outside the local mode"),
        Arguments.of(
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "needs "
                + String.join(", ", anchor, destruction, schedules, triggers)
                + " outside the local mode"));
  }

  /**
   * Cada classe excluída pela linha de comando, com a WORM do provedor e a TSA configuradas: a
   * subida é recusada com o nome do que falta.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("excludedClasses")
  void excludingAnAutoConfigurationDoesNotTurnOffTheRefusal(String excluded, String refusal)
      throws SQLException {
    try (SimulatedWorm simulated = SimulatedWorm.start(rig.db.clock)) {
      SpringApplicationBuilder application =
          worker("okei.worm.minimum-retention=P3650D").properties(simulated.properties());

      assertThat(refusal(application, withDatabase(excluded)))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageStartingWith("Refusing to start: the worker profile " + refusal)
          .hasMessageNotContaining(simulated.production)
          .hasMessageNotContaining("P3650D");
    }
  }

  /** Sem o serviço de chaves, a cifra da aplicação falha antes da conferência, com o nome dele. */
  @Test
  void excludingTheKeyServiceAlsoRefusesTheStart() throws SQLException {
    SpringApplicationBuilder application =
        withWorm(worker("okei.worm.minimum-retention=P3650D"), new VersionAppendingWorm());

    assertThat(
            refusal(
                application,
                withDatabase("io.github.okeimind.privacy.internal.keys.KeysAutoConfiguration")))
        .hasMessageContaining("io.github.okeimind.privacy.KeyService");
  }

  /** O laço de tarefas desligado por propriedade também tira a âncora, e a subida é recusada. */
  @Test
  void turningOffTheScheduledJobsDoesNotTurnOffTheRefusal() throws SQLException {
    SpringApplicationBuilder application =
        withWorm(worker("okei.worm.minimum-retention=P3650D"), new VersionAppendingWorm());
    List<String> arguments = new ArrayList<>(List.of(withDatabase()));
    arguments.add("--okei.jobs.enabled=false");

    assertThat(refusal(application, arguments.toArray(String[]::new)))
        .hasMessageContaining("needs AnchorJob, AnchorConferenceJob")
        .hasMessageContaining("okei.jobs.enabled");
  }

  /** A recusa é importada pela aplicação e fica fora da lista que a exclusão alcança. */
  @Test
  void theRefusalIsNotAnAutoConfiguration() throws IOException {
    String imports =
        new String(
            getClass()
                .getResourceAsStream(
                    "/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration"
                        + ".imports")
                .readAllBytes(),
            StandardCharsets.UTF_8);
    assertThat(imports)
        .contains("S3WormAutoConfiguration")
        .doesNotContain("WorkerStartup", "WormStartup", "WormWorker");
    assertThat(OkeiApplication.class.getAnnotation(Import.class).value())
        .contains(WorkerStartupConfiguration.class);
  }

  // O adaptador do provedor na subida

  /** Controle: a WORM do provedor em compliance nos dois buckets sobe com o job e as lápides. */
  @Test
  void workerWithTheProviderAdapterInComplianceStarts() throws SQLException {
    try (SimulatedWorm simulated = SimulatedWorm.start(rig.db.clock);
        ConfigurableApplicationContext context =
            worker("okei.worm.minimum-retention=P3650D")
                .properties(simulated.properties())
                .run(withDatabase())) {
      assertThat(context.getBean(WormPort.class).getClass().getSimpleName())
          .isEqualTo("S3WormAdapter");
      assertThat(context.getBeansOfType(AnchorJob.class)).hasSize(1);
      assertThat(context.getBeansOfType(KeyDestruction.class)).hasSize(1);
      assertThat(simulated.server.countOn(simulated.production)).isEqualTo(1);
      assertThat(simulated.server.countOn(simulated.sandbox)).isEqualTo(1);
    }
  }

  /** Estado do bucket no servidor simulado e o motivo da recusa. */
  private enum BucketState {
    WITHOUT_LOCK("no_object_lock"),
    GOVERNANCE("governance_mode"),
    SHORT("short_retention"),
    WITHOUT_DEFAULT_RETENTION("short_retention");

    final String problem;

    BucketState(String problem) {
      this.problem = problem;
    }

    void apply(SimulatedWorm simulated, String bucket) {
      switch (this) {
        case WITHOUT_LOCK -> simulated.server.plainBucket(bucket);
        case GOVERNANCE -> simulated.server.lockedBucket(bucket, "GOVERNANCE", 3653);
        case SHORT -> simulated.server.lockedBucket(bucket, "COMPLIANCE", 1);
        case WITHOUT_DEFAULT_RETENTION -> simulated.server.bucketWithoutDefaultRetention(bucket);
      }
    }
  }

  static Stream<Arguments> providerBucketsOutOfCompliance() {
    return Stream.of(WormEnvironment.values())
        .flatMap(environment ->
            Stream.of(BucketState.values()).map(state -> Arguments.of(environment, state)));
  }

  @ParameterizedTest
  @MethodSource("providerBucketsOutOfCompliance")
  void oneProviderBucketOutOfComplianceRefusesTheStart(
      WormEnvironment environment, BucketState state) {
    try (SimulatedWorm simulated = SimulatedWorm.start(rig.db.clock)) {
      state.apply(
          simulated,
          environment == WormEnvironment.PRODUCTION ? simulated.production : simulated.sandbox);

      assertThat(
              refusal(
                  worker("okei.worm.minimum-retention=P3650D").properties(simulated.properties())))
          .hasMessageContaining("the WORM bucket of the " + environment.value() + " environment")
          .hasMessageContaining(state.problem)
          .hasMessageNotContaining(simulated.production)
          .hasMessageNotContaining(simulated.sandbox);
    }
  }

  static Stream<Consumer<SimulatedS3>> failedQueries() {
    return Stream.of(
        server -> server.failing("GetObjectLockConfiguration", 500, "InternalError", 1000),
        server -> server.failing("GetObjectLockConfiguration", 503, "SlowDown", 1000),
        server -> server.failing("GetObjectLockConfiguration", 403, "AccessDenied", 1000),
        server -> server.droppingBeforeTheResponse("GetObjectLockConfiguration"),
        server -> server.answering("GetObjectLockConfiguration", "not xml"),
        server ->
            server.answering(
                "GetObjectLockConfiguration",
                "<ObjectLockConfiguration></ObjectLockConfiguration>"),
        server ->
            server.answering(
                "GetObjectLockConfiguration",
                "<ObjectLockConfiguration><ObjectLockEnabled>Enabled</ObjectLockEnabled><Rule>"
                    + "<DefaultRetention><Mode>LOCKED</Mode><Days>3653</Days></DefaultRetention>"
                    + "</Rule></ObjectLockConfiguration>"));
  }

  /** A consulta que falha ou não se entende nunca vale como modo compliance. */
  @ParameterizedTest
  @MethodSource("failedQueries")
  void aFailedLockQueryRefusesTheStart(Consumer<SimulatedS3> failure) {
    try (SimulatedWorm simulated = SimulatedWorm.start(rig.db.clock)) {
      failure.accept(simulated.server);

      assertThat(
              refusal(
                  worker("okei.worm.minimum-retention=P3650D").properties(simulated.properties())))
          .isExactlyInstanceOf(WormException.class)
          .hasMessageStartingWith("WORM bucket_lock failed:");
    }
  }

  @Test
  void workerWithTheProviderHalfConfiguredIsRefusedNamingWhatIsMissing() {
    try (SimulatedWorm simulated = SimulatedWorm.start(rig.db.clock)) {
      assertThat(
              refusal(
                  worker("okei.worm.minimum-retention=P3650D")
                      .properties(simulated.properties())
                      .properties("okei.worm.provider.write-mode=")))
          .hasMessage(
              "Refusing to start: the WORM provider configuration is incomplete; configure"
                  + " okei.worm.provider.write-mode");
    }
  }

  /** Propriedade de bucket vazia ou só com espaços conta como ausente e é nomeada. */
  @Test
  void blankBucketPropertiesAreNamedAsMissing() {
    assertThat(
            refusal(
                worker(
                    "okei.worm.minimum-retention=P3650D",
                    "okei.worm.provider.production.bucket=",
                    "okei.worm.provider.sandbox.bucket=   ")))
        .hasMessageContaining("configure okei.worm.provider.production.bucket")
        .hasMessageContaining("okei.worm.provider.sandbox.bucket")
        .hasMessageNotContaining("no WormPort adapter is available");
  }

  @Test
  void workerOutsideTheLocalModeWithoutTheMinimumRetentionDoesNotStart() {
    SpringApplicationBuilder application = withWorm(worker(), new VersionAppendingWorm());

    assertThat(refusal(application))
        .hasMessageContaining("okei.worm.minimum-retention is required outside the local mode");
  }

  static Stream<Arguments> bucketsOutOfCompliance() {
    WormBucketLock none = new WormBucketLock(WormLockMode.NONE, null);
    WormBucketLock governance = new WormBucketLock(WormLockMode.GOVERNANCE, TEN_YEARS);
    WormBucketLock shortRetention = new WormBucketLock(WormLockMode.COMPLIANCE, Duration.ofDays(1));
    WormBucketLock noRetention = new WormBucketLock(WormLockMode.COMPLIANCE, null);
    WormBucketLock simulated = new WormBucketLock(WormLockMode.SIMULATED, null);
    return Stream.of(WormEnvironment.values())
        .flatMap(environment ->
            Stream.of(
                Arguments.of(environment, none, "no_object_lock"),
                Arguments.of(environment, governance, "governance_mode"),
                Arguments.of(environment, shortRetention, "short_retention"),
                Arguments.of(environment, noRetention, "short_retention"),
                Arguments.of(environment, simulated, "simulated_outside_local_mode")));
  }

  /**
   * Um bucket fora do modo compliance e o outro em compliance: a subida é recusada, com o ambiente
   * recusado na mensagem, um caso para cada ambiente.
   */
  @ParameterizedTest
  @MethodSource("bucketsOutOfCompliance")
  void oneBucketOutOfComplianceRefusesTheStartAndNamesItsEnvironment(
      WormEnvironment environment, WormBucketLock lock, String problem) {
    VersionAppendingWorm worm = new VersionAppendingWorm().bucketLock(environment, lock);
    String other =
        environment == WormEnvironment.PRODUCTION
            ? WormEnvironment.SANDBOX.value()
            : WormEnvironment.PRODUCTION.value();
    SpringApplicationBuilder application =
        withWorm(worker("okei.worm.minimum-retention=P3650D"), worm);

    assertThat(refusal(application))
        .hasMessageContaining("the WORM bucket of the " + environment.value() + " environment")
        .hasMessageContaining(problem)
        .hasMessageNotContaining("the WORM bucket of the " + other + " environment")
        .hasMessageNotContaining("P3650D");
  }

  @Test
  void inTheLocalModeTheLocalAdapterKeepsServing(@TempDir Path directory) {
    new ApplicationContextRunner()
        .withUserConfiguration(SharedConfiguration.class, WorkerStartupConfiguration.class)
        .withConfiguration(AutoConfigurations.of(LocalWormAutoConfiguration.class))
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("worker", "test"))
        .withPropertyValues(
            TestEnvironments.TEST, LocalWormAutoConfiguration.PROPERTY + "=" + directory)
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(LocalWormAdapter.class);
          assertThat(context.getBean(WormPort.class).bucketLock(WormEnvironment.PRODUCTION).mode())
              .isEqualTo(WormLockMode.SIMULATED);
        });
  }

  @Test
  void theSimulatedModeCountsOnlyInTheLocalMode() {
    WormCompliance outside = new WormCompliance(TEN_YEARS, false);
    WormCompliance local = new WormCompliance(null, true);
    WormBucketLock simulated = new WormBucketLock(WormLockMode.SIMULATED, null);
    WormRetention version = new WormRetention(WormLockMode.SIMULATED, null);

    assertThat(outside.bucketProblem(simulated))
        .hasValue(WormCompliance.BucketProblem.SIMULATED_OUTSIDE_LOCAL_MODE);
    assertThat(local.bucketProblem(simulated)).isEmpty();
    assertThat(outside.versionCompliant(java.util.Optional.of(version), Instant.EPOCH)).isFalse();
    assertThat(local.versionCompliant(java.util.Optional.of(version), Instant.EPOCH)).isTrue();
  }

  // Leitura: a retenção de cada versão

  private VersionAppendingWorm worm;
  private Instant firstCreatedAt;

  @BeforeEach
  void twoCheckpointsOnTheDouble() throws SQLException {
    rig.reset();
    worm = new VersionAppendingWorm();
    rig.worm = worm;
    rig.compliance = new WormCompliance(TEN_YEARS, false);
    AuditScope scope = rig.envelopeWithEvents(PRODUCTION, 2);
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(1);
    rig.append(scope, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(2);
    firstCreatedAt = rig.row(PRODUCTION, 1).orElseThrow().header().createdAt();
  }

  static Stream<Arguments> versionsOutOfCompliance() {
    return Stream.of(
        Arguments.of("sem bloqueio", new WormRetention(WormLockMode.NONE, null)),
        Arguments.of(
            "governance",
            new WormRetention(WormLockMode.GOVERNANCE, VersionAppendingWorm.RETAIN_UNTIL)),
        Arguments.of(
            "retenção curta",
            new WormRetention(
                WormLockMode.COMPLIANCE,
                Instant.parse("2026-12-19T10:00:00Z").plus(TEN_YEARS).minusSeconds(1))),
        Arguments.of(
            "simulado fora do modo local", new WormRetention(WormLockMode.SIMULATED, null)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("versionsOutOfCompliance")
  void versionOutOfComplianceFailsTheFullVerificationAndAlertsTheDailyConference(
      String name, WormRetention retention) throws SQLException {
    worm.retentionOfEveryVersion(retention);

    VerificationReport report = rig.verifyWithWorm(PRODUCTION);
    AnchorConference.Result conference = rig.conference().run(PRODUCTION);

    assertThat(report.passed()).isFalse();
    assertThat(report.checkpointFindings())
        .containsExactly(
            new CheckpointFinding(1, List.of(Reason.WORM_NOT_COMPLIANT)),
            new CheckpointFinding(2, List.of(Reason.WORM_NOT_COMPLIANT)));
    assertThat(conference.alerts())
        .contains(
            new AnchorConference.Alert(AnchorAlert.DIVERGENCE, 1, AnchorConference.NOT_COMPLIANT),
            new AnchorConference.Alert(AnchorAlert.DIVERGENCE, 2, AnchorConference.NOT_COMPLIANT));
  }

  // Leitura com o adaptador do provedor

  private void twoCheckpointsOn(WormPort provider) throws SQLException {
    rig.reset();
    rig.worm = provider;
    rig.compliance = new WormCompliance(TEN_YEARS, false);
    AuditScope scope = rig.envelopeWithEvents(PRODUCTION, 2);
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(1);
    rig.append(scope, 1);
    rig.db.clock.advance(Duration.ofMinutes(5));
    assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(2);
  }

  /** O job, a verificação completa e a conferência, com cada estado da retenção no provedor. */
  @Test
  void theProviderAdapterServesTheJobAndTheVerificationAndReportsEveryState() throws SQLException {
    try (SimulatedWorm simulated = SimulatedWorm.start(rig.db.clock)) {
      twoCheckpointsOn(simulated.conditional());
      Instant until = rig.db.clock.instant().plus(TEN_YEARS).plusSeconds(1);

      assertThat(rig.verifyWithWorm(PRODUCTION).passed()).isTrue();
      assertThat(rig.conference().run(PRODUCTION).alerts()).isEmpty();

      Map<String, Runnable> states = new LinkedHashMap<>();
      states.put(
          "sem retenção",
          () -> simulated.server.retainEveryVersion(simulated.production, null, null));
      states.put(
          "governance",
          () -> simulated.server.retainEveryVersion(simulated.production, "GOVERNANCE", until));
      states.put(
          "retenção curta",
          () ->
              simulated.server.retainEveryVersion(
                  simulated.production, "COMPLIANCE", until.minus(Duration.ofDays(1))));
      states.put(
          "sem bloqueio", () -> simulated.server.relock(simulated.production, false, null, 0));
      for (Map.Entry<String, Runnable> state : states.entrySet()) {
        state.getValue().run();
        assertThat(rig.verifyWithWorm(PRODUCTION).checkpointFindings())
            .as(state.getKey())
            .containsExactly(
                new CheckpointFinding(1, List.of(Reason.WORM_NOT_COMPLIANT)),
                new CheckpointFinding(2, List.of(Reason.WORM_NOT_COMPLIANT)));
        assertThat(rig.conference().run(PRODUCTION).alerts()).as(state.getKey()).hasSize(2);
      }
    }
  }

  /**
   * Os quatro estados sobre o SeaweedFS do Compose, que atende o Object Lock: a retenção curta, o
   * governance e a falta de bloqueio, em qualquer dos dois buckets, recusam a subida e reprovam a
   * verificação; o compliance sobe e passa. A retenção curta tem um dia, porque o servidor recusa
   * menos. O servidor usa o relógio real, e por isso o prazo de compliance tem folga.
   */
  @Test
  void theFourStatesOverTheComposeServer() throws SQLException {
    try (SeaweedFs seaweed = SeaweedFs.start()) {
      String compliant = seaweed.lockedBucket("COMPLIANCE", 7300);
      String otherCompliant = seaweed.lockedBucket("COMPLIANCE", 7300);
      try (ConfigurableApplicationContext context =
          worker("okei.worm.minimum-retention=P3650D")
              .properties(seaweed.properties(compliant, otherCompliant))
              .run(withDatabase())) {
        assertThat(context.getBeansOfType(AnchorJob.class)).hasSize(1);
      }
      twoCheckpointsOn(seaweed.adapter(compliant, otherCompliant));
      assertThat(rig.verifyWithWorm(PRODUCTION).passed()).isTrue();
      assertThat(rig.conference().run(PRODUCTION).alerts()).isEmpty();

      Map<String, String> states = new LinkedHashMap<>();
      states.put("no_object_lock", seaweed.bucket(false));
      states.put("governance_mode", seaweed.lockedBucket("GOVERNANCE", 7300));
      states.put("short_retention", seaweed.lockedBucket("COMPLIANCE", 1));
      for (Map.Entry<String, String> state : states.entrySet()) {
        for (WormEnvironment environment : WormEnvironment.values()) {
          boolean production = environment == WormEnvironment.PRODUCTION;
          assertThat(
                  refusal(
                      worker("okei.worm.minimum-retention=P3650D")
                          .properties(
                              seaweed.properties(
                                  production ? state.getValue() : compliant,
                                  production ? otherCompliant : state.getValue()))))
              .hasMessageContaining(
                  "the WORM bucket of the " + environment.value() + " environment")
              .hasMessageContaining(state.getKey());
        }
        twoCheckpointsOn(seaweed.adapter(state.getValue(), otherCompliant));
        assertThat(rig.verifyWithWorm(PRODUCTION).checkpointFindings())
            .as(state.getKey())
            .containsExactly(
                new CheckpointFinding(1, List.of(Reason.WORM_NOT_COMPLIANT)),
                new CheckpointFinding(2, List.of(Reason.WORM_NOT_COMPLIANT)));
      }
    }
  }

  /** Falha na consulta da retenção: a verificação não passa e a conferência não confere. */
  @Test
  void aFailedRetentionQueryNeverPassesTheVerification() throws SQLException {
    try (SimulatedWorm simulated = SimulatedWorm.start(rig.db.clock)) {
      twoCheckpointsOn(simulated.conditional());
      List<Consumer<SimulatedS3>> failures =
          List.of(
              server -> server.failing("GetObjectRetention", 500, "InternalError", 1000),
              server -> server.failing("GetObjectRetention", 503, "SlowDown", 1000),
              server -> server.failing("GetObjectRetention", 403, "AccessDenied", 1000),
              server -> server.droppingBeforeTheResponse("GetObjectRetention"),
              server -> server.answering("GetObjectRetention", "not xml"),
              server -> server.answering("GetObjectRetention", "<Retention></Retention>"),
              server ->
                  server.answering(
                      "GetObjectRetention",
                      "<Retention><Mode>LOCKED</Mode><RetainUntilDate>2999-01-01T00:00:00Z"
                          + "</RetainUntilDate></Retention>"));
      for (Consumer<SimulatedS3> failure : failures) {
        simulated.server.healthy();
        failure.accept(simulated.server);
        assertThatThrownBy(() -> rig.verifyWithWorm(PRODUCTION))
            .isExactlyInstanceOf(WormException.class);
        assertThat(rig.conference().run(PRODUCTION).outcome())
            .isEqualTo(AnchorConference.Outcome.WORM_UNAVAILABLE);
      }
    }
  }

  @Test
  void retentionThatEndsExactlyAtTheMinimumPassesAndOneSecondLessFails() throws SQLException {
    String key = CheckpointWorm.key(PRODUCTION, 1);
    worm.retention(
        key, "1", new WormRetention(WormLockMode.COMPLIANCE, firstCreatedAt.plus(TEN_YEARS)));
    assertThat(rig.verifyWithWorm(PRODUCTION).passed()).isTrue();

    worm.retention(
        key,
        "1",
        new WormRetention(WormLockMode.COMPLIANCE, firstCreatedAt.plus(TEN_YEARS).minusSeconds(1)));
    assertThat(rig.verifyWithWorm(PRODUCTION).checkpointFindings())
        .containsExactly(new CheckpointFinding(1, List.of(Reason.WORM_NOT_COMPLIANT)));
  }

  @Test
  void everyVersionInComplianceModePasses() throws SQLException {
    VerificationReport report = rig.verifyWithWorm(PRODUCTION);
    AnchorConference.Result conference = rig.conference().run(PRODUCTION);

    assertThat(report.passed()).isTrue();
    assertThat(report.checkpointFindings()).isEmpty();
    assertThat(conference.alerts()).isEmpty();
  }

  /** Controle negativo: sem a conferência do modo, a versão em governance passa. */
  @Test
  void withoutTheComplianceCheckTheGovernanceVersionPasses() throws SQLException {
    worm.retentionOfEveryVersion(
        new WormRetention(WormLockMode.GOVERNANCE, VersionAppendingWorm.RETAIN_UNTIL));

    VerificationReport report =
        rig.verifyWithWorm(
            PRODUCTION,
            new WormVerifier.Controls(true, true, true, true, true, true, true, false, true));

    assertThat(report.passed()).isTrue();
  }
}
