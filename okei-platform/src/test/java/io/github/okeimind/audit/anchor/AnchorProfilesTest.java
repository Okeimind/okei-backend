package io.github.okeimind.audit.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.github.okeimind.shared.ControlStartupRun;
import io.github.okeimind.shared.TimestampPort;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * O job e a escrita em {@code checkpoints/} existem só no perfil {@code worker}. O pacote da âncora
 * fala com a WORM só pela {@link CheckpointWorm}, que monta só chaves de {@code
 * checkpoints/{ambiente}/}, e usa a {@link TimestampPort} e a {@link WormPort} só pelas interfaces
 * da raiz de {@code shared}, sem nenhum adaptador.
 */
class AnchorProfilesTest {

  private static final String PACKAGE = "io.github.okeimind.audit.anchor";

  @Test
  void workerHasTheJobAndTheCheckpointWriter() {
    AnchorScheduleTest.runner()
        .run(context ->
            assertThat(context)
                .hasNotFailed()
                .hasSingleBean(AnchorJob.class)
                .hasSingleBean(Checkpointer.class)
                .hasSingleBean(AnchorMetrics.class)
                .hasSingleBean(AnchorConference.class)
                .hasSingleBean(AnchorConferenceJob.class));
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "seal", "validator"})
  void otherProfilesHaveNeitherTheJobNorTheCheckpointWriter(String profile) {
    AnchorScheduleTest.runner()
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profile))
        .run(context ->
            assertThat(context)
                .hasNotFailed()
                .doesNotHaveBean(AnchorJob.class)
                .doesNotHaveBean(Checkpointer.class)
                .doesNotHaveBean(AnchorMetrics.class)
                .doesNotHaveBean(AnchorConference.class)
                .doesNotHaveBean(AnchorConferenceJob.class));
  }

  /** A primeira rodada da subida existe onde há tarefas agendadas, e só no {@code worker}. */
  @ParameterizedTest
  @ValueSource(strings = {"worker", "api", "seal", "validator"})
  void theStartupRunOfTheConferenceExistsOnlyInTheWorkerWithScheduling(String profile) {
    AnchorScheduleTest.runner()
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profile))
        .withUserConfiguration(Scheduling.class)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBeansOfType(ControlStartupRun.class))
              .hasSize(profile.equals("worker") ? 1 : 0);
        });
    AnchorScheduleTest.runner()
        .run(context -> assertThat(context).doesNotHaveBean(ControlStartupRun.class));
  }

  @EnableScheduling
  static class Scheduling {}

  /**
   * As métricas da âncora só existem no {@code worker}, e nem nele há instante de conclusão antes
   * da primeira: nenhum papel o publica em zero. A série que nasce com a conclusão é provada com o
   * banco, em {@link SecurityControlGaugesIT}.
   */
  @ParameterizedTest
  @ValueSource(strings = {"worker", "api", "seal", "validator"})
  void noRoleStartsWithALastSuccessGaugeAtZero(String profile) {
    io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
        new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    AnchorScheduleTest.runner()
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profile))
        .withBean(io.micrometer.core.instrument.MeterRegistry.class, () -> registry)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(registry.find("okei.anchor.halted").gauges())
              .as("controle: as métricas da âncora estão neste registro só no worker")
              .hasSize(profile.equals("worker") ? 2 : 0);
          assertThat(registry.getMeters())
              .noneMatch(meter -> meter.getId().getName().endsWith(".last.success"));
        });
  }

  /**
   * Com a WORM do provedor configurada, o job do {@code worker} usa o adaptador dela; nos outros
   * perfis não há job, e o {@code validator} não tem nem a porta.
   */
  @ParameterizedTest
  @ValueSource(strings = {"worker", "api", "seal", "validator"})
  void theProviderAdapterFeedsTheJobOnlyInTheWorker(String profile) {
    new org.springframework.boot.test.context.runner.ApplicationContextRunner()
        .withConfiguration(
            org.springframework.boot.autoconfigure.AutoConfigurations.of(
                io.github.okeimind.shared.adapters.worm.S3WormAutoConfiguration.class,
                AnchorAutoConfiguration.class))
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profile))
        .withBean(
            javax.sql.DataSource.class, () -> org.mockito.Mockito.mock(javax.sql.DataSource.class))
        .withBean(
            net.javacrumbs.shedlock.core.LockProvider.class,
            () -> org.mockito.Mockito.mock(net.javacrumbs.shedlock.core.LockProvider.class))
        .withBean(TimestampPort.class, () -> org.mockito.Mockito.mock(TimestampPort.class))
        .withBean(
            java.time.Clock.class,
            () ->
                java.time.Clock.fixed(
                    Instant.parse("2026-12-19T10:00:00Z"), java.time.ZoneOffset.UTC))
        .withPropertyValues(
            "okei.environment=production",
            "okei.worm.minimum-retention=P3650D",
            "okei.worm.provider.endpoint=https://203.0.113.10",
            "okei.worm.provider.region=us-east-1",
            "okei.worm.provider.access-key=unused",
            "okei.worm.provider.secret-key=unused",
            "okei.worm.provider.production.bucket=unused-production",
            "okei.worm.provider.sandbox.bucket=unused-sandbox",
            "okei.worm.provider.write-mode=conditional")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBeansOfType(WormPort.class))
              .hasSize(profile.equals("validator") ? 0 : 1);
          assertThat(context.getBeansOfType(AnchorJob.class))
              .hasSize(profile.equals("worker") ? 1 : 0);
        });
  }

  /** A conferência do carimbo guardado, sem rede, existe só no {@code worker}. */
  @ParameterizedTest
  @ValueSource(strings = {"worker", "seal", "api", "validator"})
  void theStoredStampCheckExistsOnlyInTheWorker(String profile) {
    new org.springframework.boot.test.context.runner.ApplicationContextRunner()
        .withConfiguration(
            org.springframework.boot.autoconfigure.AutoConfigurations.of(
                io.github.okeimind.shared.outbound.OutboundAutoConfiguration.class,
                io.github.okeimind.shared.adapters.tsa.TsaAutoConfiguration.class))
        .withBean(
            java.time.Clock.class,
            () ->
                java.time.Clock.fixed(
                    Instant.parse("2026-12-19T10:00:00Z"), java.time.ZoneOffset.UTC))
        .withBean(
            io.micrometer.core.instrument.MeterRegistry.class,
            io.micrometer.core.instrument.simple.SimpleMeterRegistry::new)
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profile, "test"))
        .withPropertyValues(
            "okei.environment=test",
            "okei.outbound.allow-loopback=true",
            "okei.tsa.sandbox.url=http://127.0.0.1:9/tsa",
            "okei.tsa.sandbox.trust-anchors="
                + AnchorTestPki.get().anchorOf(AnchorTestPki.get().sandbox))
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBeansOfType(io.github.okeimind.shared.StoredTimestampCheck.class))
              .as(profile)
              .hasSize(profile.equals("worker") ? 1 : 0);
        });
  }

  @Test
  void keysAreOnlyUnderTheCheckpointPrefixOfTheEnvironment() {
    assertThat(CheckpointWorm.key("production", 1))
        .isEqualTo("checkpoints/production/00000000000000000001");
    assertThat(CheckpointWorm.key("sandbox", 288L * 365 * 100))
        .isEqualTo("checkpoints/sandbox/00000000000010512000");
    assertThat(CheckpointWorm.prefix("sandbox")).isEqualTo("checkpoints/sandbox/");
    for (String environment : List.of("local", "test", "", "PRODUCTION", "production/..")) {
      assertThatThrownBy(() -> CheckpointWorm.prefix(environment))
          .as(environment)
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() -> CheckpointWorm.key("production", 0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /**
   * Numa rodada que grava, regrava e para, toda chave e prefixo pedidos à porta são do ambiente.
   */
  @Test
  void everyKeyTheJobAsksTheWormForIsUnderTheCheckpointPrefixOfTheEnvironment() {
    UnitRig rig = new UnitRig(Instant.parse("2026-12-19T10:00:00Z"));
    RecordingWorm recording = new RecordingWorm(rig.worm);
    Checkpointer checkpointer =
        new Checkpointer(
            rig.store, recording, rig.timestamps, rig.clock, rig.metrics, Checkpointer.Hooks.NONE);
    for (String environment : List.of("production", "sandbox")) {
      rig.store.heads(environment, List.of(UnitRig.head(environment, 1)));
      checkpointer.run(environment);
      rig.clock.advance(java.time.Duration.ofHours(1));
      checkpointer.run(environment);
      rig.store.checkpoints.get(environment).remove(2L);
      rig.clock.advance(java.time.Duration.ofHours(1));
      checkpointer.run(environment);
    }
    assertThat(recording.keys).isNotEmpty();
    assertThat(recording.keys)
        .allSatisfy(
            key -> assertThat(key).matches("checkpoints/(production|sandbox)/([0-9]{20})?"));
    assertThat(recording.keys).anyMatch(key -> key.startsWith("checkpoints/sandbox/"));
  }

  @Test
  void onlyCheckpointWormUsesTheWormPortAndNoAnchorClassUsesAnAdapter() {
    JavaClasses classes =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(PACKAGE);
    assertThat(classes.contain(PACKAGE + ".Checkpointer")).isTrue();
    assertThat(dependents(classes, WormPort.class.getName()))
        .containsExactlyInAnyOrder(
            PACKAGE + ".CheckpointWorm",
            PACKAGE + ".Checkpointer",
            PACKAGE + ".AnchorAutoConfiguration",
            PACKAGE + ".AnchorConference",
            PACKAGE + ".WormVerifier");
    assertThat(accessors(classes, WormPort.class.getName()))
        .containsExactly(PACKAGE + ".CheckpointWorm");
    assertThat(dependents(classes, TimestampPort.class.getName()))
        .containsExactlyInAnyOrder(PACKAGE + ".Checkpointer", PACKAGE + ".AnchorAutoConfiguration");
    for (JavaClass type : classes) {
      assertThat(
              type.getDirectDependenciesFromSelf().stream()
                  .map(d -> d.getTargetClass().getPackageName())
                  .filter(p -> p.startsWith("io.github.okeimind.shared.adapters"))
                  .toList())
          .as(type.getName())
          .isEmpty();
    }
  }

  private static Set<String> dependents(JavaClasses classes, String target) {
    return classes.stream()
        .filter(type ->
            type.getDirectDependenciesFromSelf().stream()
                .anyMatch(d -> d.getTargetClass().getName().equals(target)))
        .map(JavaClass::getName)
        .collect(Collectors.toSet());
  }

  /** Classes que chamam um método da porta. */
  private static Set<String> accessors(JavaClasses classes, String target) {
    return classes.stream()
        .filter(type ->
            type.getMethodCallsFromSelf().stream()
                .anyMatch(call -> call.getTargetOwner().getName().equals(target)))
        .map(JavaClass::getName)
        .collect(Collectors.toSet());
  }

  /** WORM que guarda toda chave e prefixo pedidos. */
  private static final class RecordingWorm implements WormPort {

    final List<String> keys = new ArrayList<>();
    private final VersionAppendingWorm delegate;

    RecordingWorm(VersionAppendingWorm delegate) {
      this.delegate = delegate;
    }

    @Override
    public String putIfAbsent(String key, byte[] content) {
      keys.add(key);
      return delegate.putIfAbsent(key, content);
    }

    @Override
    public Optional<byte[]> read(String key, String versionId) {
      keys.add(key);
      return delegate.read(key, versionId);
    }

    @Override
    public List<String> list(String prefix) {
      keys.add(prefix);
      return delegate.list(prefix);
    }

    @Override
    public List<String> versions(String key) {
      keys.add(key);
      return delegate.versions(key);
    }

    @Override
    public Optional<io.github.okeimind.shared.WormRetention> retention(
        String key, String versionId) {
      keys.add(key);
      return delegate.retention(key, versionId);
    }

    @Override
    public io.github.okeimind.shared.WormBucketLock bucketLock(
        io.github.okeimind.shared.WormEnvironment environment) {
      return delegate.bucketLock(environment);
    }
  }
}
