package io.github.okeimind.audit.anchor;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.audit.anchor.Checkpointer.Round;
import io.github.okeimind.shared.TimestampPort;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.tsa.TsaProperties;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Periodicidade do job com o relógio simulado nos limites, em segundo inteiro, em {@code .500} e em
 * microssegundos: com cabeça que avançou, no máximo um checkpoint a cada 5 minutos contados do
 * {@code created_at} do último; sem cabeça que avançou, o batimento com 1 hora; sem checkpoint
 * anterior, nada. Também a trava do ShedLock contra os prazos da TSA e da WORM.
 */
class AnchorScheduleTest {

  private static final String EMPTY_ROOT =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

  @ParameterizedTest
  @ValueSource(
      strings = {"2026-12-19T10:00:00Z", "2026-12-19T10:00:00.500Z", "2026-12-19T10:00:00.123456Z"})
  void advancedHeadsWriteAtMostOneCheckpointEveryFiveMinutes(String start) {
    Instant t0 = Instant.parse(start);
    UnitRig rig = new UnitRig(t0);
    Checkpointer checkpointer = rig.checkpointer();
    rig.store.heads("production", List.of(UnitRig.head("a", 1)));

    Round first = checkpointer.run("production");
    assertThat(first.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(first.written().id()).isEqualTo(1);
    assertThat(first.written().header().createdAt()).isEqualTo(t0);

    rig.store.heads("production", List.of(UnitRig.head("a", 2), UnitRig.head("b", 1)));
    rig.clock.set(t0.plus(Duration.ofMinutes(4)).plusSeconds(59).plusMillis(999));
    Round early = checkpointer.run("production");
    assertThat(early.outcome()).isEqualTo(Outcome.IDLE);
    assertThat(rig.timestamps.digests).hasSize(1);

    rig.clock.set(t0.plus(Duration.ofMinutes(5)));
    Round due = checkpointer.run("production");
    assertThat(due.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(due.written().id()).isEqualTo(2);
    assertThat(due.written().header().createdAt()).isEqualTo(t0.plus(Duration.ofMinutes(5)));
    assertThat(due.written().header().leafCount()).isEqualTo(2);
    assertThat(due.written().header().prevCheckpointHash())
        .isEqualTo(first.written().checkpointHash());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"2026-12-19T10:00:00Z", "2026-12-19T10:00:00.500Z", "2026-12-19T10:00:00.123456Z"})
  void withoutAdvancedHeadsTheHeartbeatComesWhenTheLastIsOneHourOld(String start) {
    Instant t0 = Instant.parse(start);
    UnitRig rig = new UnitRig(t0);
    Checkpointer checkpointer = rig.checkpointer();
    rig.store.heads("production", List.of(UnitRig.head("a", 1)));
    assertThat(checkpointer.run("production").outcome()).isEqualTo(Outcome.WRITTEN);

    rig.clock.set(t0.plus(Duration.ofMinutes(59)).plusSeconds(59).plusMillis(999));
    assertThat(checkpointer.run("production").outcome()).isEqualTo(Outcome.IDLE);
    assertThat(rig.timestamps.digests).hasSize(1);

    rig.clock.set(t0.plus(Duration.ofHours(1)));
    Round heartbeat = checkpointer.run("production");
    assertThat(heartbeat.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(heartbeat.written().id()).isEqualTo(2);
    assertThat(heartbeat.written().header().leafCount()).isZero();
    assertThat(heartbeat.written().leaves()).isEmpty();
    assertThat(heartbeat.written().header().merkleRoot()).isEqualTo(EMPTY_ROOT);
    assertThat(heartbeat.written().header().createdAt()).isEqualTo(t0.plus(Duration.ofHours(1)));
  }

  @Test
  void withoutAnyCheckpointAndWithoutAdvancedHeadsThereIsNoHeartbeat() {
    UnitRig rig = new UnitRig(Instant.parse("2026-12-19T10:00:00Z"));
    Checkpointer checkpointer = rig.checkpointer();
    for (int hour = 0; hour < 3; hour++) {
      assertThat(checkpointer.run("production").outcome()).isEqualTo(Outcome.IDLE);
      rig.clock.advance(Duration.ofHours(1));
    }
    assertThat(rig.timestamps.digests).isEmpty();
    assertThat(rig.worm.list("")).isEmpty();
  }

  @Test
  void idsAreContiguousPerEnvironmentFromOne() {
    UnitRig rig = new UnitRig(Instant.parse("2026-12-19T10:00:00Z"));
    Checkpointer checkpointer = rig.checkpointer();
    rig.store.heads("production", List.of(UnitRig.head("p", 1)));
    rig.store.heads("sandbox", List.of(UnitRig.head("s", 1)));
    assertThat(checkpointer.run("production").written().id()).isEqualTo(1);
    assertThat(checkpointer.run("sandbox").written().id()).isEqualTo(1);
    for (long id = 2; id <= 4; id++) {
      rig.clock.advance(Duration.ofHours(1));
      assertThat(checkpointer.run("production").written().id()).isEqualTo(id);
    }
    assertThat(rig.worm.list("checkpoints/"))
        .containsExactly(
            "checkpoints/production/00000000000000000001",
            "checkpoints/production/00000000000000000002",
            "checkpoints/production/00000000000000000003",
            "checkpoints/production/00000000000000000004",
            "checkpoints/sandbox/00000000000000000001");
  }

  // Trava do ShedLock

  @Test
  void annotationsUseTheSamePropertiesAndDefaultsAsTheConfiguration() throws Exception {
    Method checkpoint = AnchorJob.class.getMethod("checkpoint");
    SchedulerLock lock = checkpoint.getAnnotation(SchedulerLock.class);
    Scheduled scheduled = checkpoint.getAnnotation(Scheduled.class);
    assertThat(lock.lockAtMostFor()).isEqualTo("${okei.audit.anchor.lock-at-most-for:PT5M}");
    assertThat(scheduled.fixedDelayString()).isEqualTo("${okei.audit.anchor.interval:PT1M}");
    AnchorProperties defaults = bind(Map.of());
    assertThat(defaults.lockAtMostFor()).isEqualTo(Duration.ofMinutes(5));
    assertThat(defaults.interval()).isEqualTo(Duration.ofMinutes(1));
  }

  /**
   * A trava padrão passa da soma dos prazos da TSA (5 s de conexão e 10 s de leitura) e da WORM,
   * nos dois ambientes; uma trava menor que essa soma é recusada.
   */
  @Test
  void defaultLockIsLongerThanTheTsaAndWormTimeoutsOfBothEnvironments() {
    TsaProperties tsa = tsa(Map.of());
    assertThat(tsa.connectTimeout()).isEqualTo(Duration.ofSeconds(5));
    assertThat(tsa.readTimeout()).isEqualTo(Duration.ofSeconds(10));
    assertThat(AnchorAutoConfiguration.DEFAULT_TSA_CONNECT_TIMEOUT).isEqualTo(tsa.connectTimeout());
    assertThat(AnchorAutoConfiguration.DEFAULT_TSA_READ_TIMEOUT).isEqualTo(tsa.readTimeout());
    AnchorProperties defaults = bind(Map.of());
    Duration budget = defaults.roundBudget(tsa.connectTimeout(), tsa.readTimeout());
    assertThat(budget).isEqualTo(Duration.ofSeconds(90));
    assertThat(defaults.lockAtMostFor()).isGreaterThan(budget);
    defaults.requireLockCovers(tsa.connectTimeout(), tsa.readTimeout());
  }

  @Test
  void workerDoesNotStartWithALockShorterThanASlowRound() {
    runner()
        .withPropertyValues("okei.audit.anchor.lock-at-most-for=PT10S")
        .run(context -> assertThat(context).hasFailed());
    runner()
        .withPropertyValues("okei.audit.anchor.lock-at-most-for=PT90S")
        .run(context -> assertThat(context).hasFailed());
    runner()
        .withPropertyValues("okei.tsa.read-timeout=5m")
        .run(context -> assertThat(context).hasFailed());
    runner()
        .withPropertyValues("okei.audit.anchor.lock-at-most-for=PT91S")
        .run(context -> assertThat(context).hasNotFailed().hasSingleBean(AnchorJob.class));
    runner().run(context -> assertThat(context).hasNotFailed().hasSingleBean(AnchorJob.class));
  }

  static ApplicationContextRunner runner() {
    return new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(AnchorAutoConfiguration.class))
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("worker"))
        .withPropertyValues("okei.worm.minimum-retention=P3650D")
        .withBean(DataSource.class, () -> Mockito.mock(DataSource.class))
        .withBean(LockProvider.class, () -> Mockito.mock(LockProvider.class))
        .withBean(WormPort.class, io.github.okeimind.shared.adapters.worm.VersionAppendingWorm::new)
        .withBean(TimestampPort.class, () -> Mockito.mock(TimestampPort.class))
        .withBean(
            Clock.class,
            () -> Clock.fixed(Instant.parse("2026-12-19T10:00:00Z"), java.time.ZoneOffset.UTC));
  }

  private static AnchorProperties bind(Map<String, String> values) {
    return new Binder(new MapConfigurationPropertySource(values))
        .bindOrCreate(AnchorProperties.PREFIX, Bindable.of(AnchorProperties.class));
  }

  private static TsaProperties tsa(Map<String, String> values) {
    return new Binder(new MapConfigurationPropertySource(values))
        .bindOrCreate("okei.tsa", Bindable.of(TsaProperties.class));
  }
}
