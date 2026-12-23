package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.CheckpointFinding;
import io.github.okeimind.audit.verify.Reason;
import io.github.okeimind.audit.verify.VerificationReport;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.shared.SharedConfiguration;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.WormBucketLock;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormLockMode;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.WormRetention;
import io.github.okeimind.shared.adapters.worm.LocalWormAdapter;
import io.github.okeimind.shared.adapters.worm.LocalWormAutoConfiguration;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import io.github.okeimind.shared.adapters.worm.WormWorkerAutoConfiguration;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
 * mensagem. No modo local, o adaptador local continua atendendo.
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
        .properties(
            "okei.tsa.production.url=https://203.0.113.10/tsa",
            "okei.tsa.production.trust-anchors=" + pki.anchorOf(pki.production),
            "spring.task.scheduling.pool.size=1")
        .properties(properties);
  }

  /** A recusa da subida: a causa mais funda da falha, ou ela mesma quando não tem causa. */
  private static Throwable refusal(SpringApplicationBuilder application) {
    Throwable failure = null;
    try {
      application.run().close();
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
        .hasMessageNotContaining("203.0.113.10")
        .hasMessageNotContaining("P3650D");
  }

  @Test
  void workerWithOneBucketPropertyAndNoAdapterNamesOnlyTheOtherAndNoValue() {
    SpringApplicationBuilder application =
        worker(
            "okei.worm.minimum-retention=P3650D",
            "okei.worm.provider.production.bucket=" + BUCKET_VALUE);

    assertThat(refusal(application))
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

    // Argumentos de linha de comando: valem sobre o application.yml, que desliga o DataSource
    try (ConfigurableApplicationContext context =
        application.run(
            "--spring.autoconfigure.exclude=",
            "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
            "--spring.datasource.username=app_worker",
            "--spring.datasource.password=" + rig.db.database.passwordOf("app_worker"),
            "--spring.flyway.enabled=false",
            "--okei.jobs.poll-interval=1h",
            "--okei.keystore.maintenance.username=unused",
            "--okei.keystore.maintenance.password=unused")) {
      assertThat(context.getBeansOfType(WormPort.class)).hasSize(1);
      assertThat(context.getBeansOfType(AnchorJob.class)).hasSize(1);
      assertThat(context.getBeansOfType(AnchorConferenceJob.class)).hasSize(1);
      assertThat(context.isRunning()).isTrue();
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
        .withUserConfiguration(SharedConfiguration.class)
        .withConfiguration(
            AutoConfigurations.of(
                LocalWormAutoConfiguration.class, WormWorkerAutoConfiguration.class))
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
