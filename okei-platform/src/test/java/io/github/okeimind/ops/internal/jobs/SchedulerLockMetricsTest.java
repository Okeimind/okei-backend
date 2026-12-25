package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** O contador e o log do corte da trava, com o banco simulado. */
class SchedulerLockMetricsTest {

  private static final String METRIC = "okei.scheduler.lock.clock.anomaly";
  private static final String TASK = "audit-anchor";
  private static final Instant NOW = Instant.parse("2026-12-24T10:11:12.345Z");

  private final LockProvider locks = mock(LockProvider.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final SimpleLock lock = mock(SimpleLock.class);
  private final List<String> retries = new ArrayList<>();
  private final SchedulerLocks.LimitedLocks limited =
      new SchedulerLocks.LimitedLocks(
          locks,
          jdbc,
          mock(PlatformTransactionManager.class),
          registry,
          (task, delay) -> retries.add(task + " " + delay));

  private final Logger logger = (Logger) LoggerFactory.getLogger(SchedulerLocks.class);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

  @BeforeEach
  void theLockIsFree() {
    logged.start();
    logger.addAppender(logged);
    when(locks.lock(any())).thenReturn(Optional.of(lock));
  }

  @AfterEach
  void detach() {
    logger.detachAppender(logged);
  }

  private List<String> lines() {
    assertThat(logged.list).allMatch(event -> event.getThrowableProxy() == null);
    return logged.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
  }

  private void cut(int rows) {
    when(jdbc.update(anyString(), any(), any(), any())).thenReturn(rows);
  }

  private static LockConfiguration task(String name) {
    return new LockConfiguration(NOW, name, Duration.ofMinutes(5), Duration.ZERO);
  }

  private double count(String task) {
    return registry.get(METRIC).tag("task", task).counter().count();
  }

  @Test
  void aCutCountsOnceForItsTaskAndLogsOnlyTheName() {
    cut(1);
    assertThat(limited.lock(task(TASK))).containsSame(lock);
    cut(0);
    limited.lock(task(TASK));
    limited.lock(task("keystore-rewrite"));

    assertThat(lines())
        .singleElement()
        .asString()
        .contains("scheduler lock limited to the longest run of its task: task=" + TASK)
        .doesNotContain("PT5M", "300000", "10:11:12", "lock_until");
    assertThat(count(TASK)).isEqualTo(1);
    assertThat(count("keystore-rewrite")).isZero();
  }

  /** A série da tarefa nasce em zero na primeira tentativa, só com o nome da tarefa. */
  @Test
  void withoutACutTheSeriesExistsAtZeroAndNothingIsLogged() {
    cut(0);
    limited.lock(task(TASK));
    assertThat(lines()).isEmpty();
    assertThat(count(TASK)).isZero();
    assertThat(registry.getMeters())
        .extracting(Meter::getId)
        .singleElement()
        .satisfies(id -> assertThat(id.getTags()).isEqualTo(List.of(Tag.of("task", TASK))));
  }

  /**
   * O corte vem antes, com o nome e o teto da tarefa, em milissegundos: a trava configurada em 5
   * minutos aceita os 15 que outra instância pode ter gravado. Fora da lista, ou acima do teto, o
   * que só o modo local aceita, vale o prazo configurado.
   */
  @ParameterizedTest
  @CsvSource({
    "audit-anchor, PT5M, 900000",
    "audit-anchor, PT15M, 900000",
    "audit-anchor, PT20M, 1200000",
    "audit-anchor-conference, PT1H, 7200000",
    "keystore-rewrite, PT30M, 1800000",
    "destruction-verifier, PT30M, 1800000",
    "unlisted, PT5M, 300000"
  })
  void theCutComesBeforeTheAcquisitionWithTheCeilingOfTheTask(
      String task, Duration configured, long limit) {
    cut(0);
    LockConfiguration configuration = new LockConfiguration(NOW, task, configured, Duration.ZERO);

    limited.lock(configuration);

    InOrder order = inOrder(jdbc, locks);
    order.verify(jdbc).update(anyString(), eq(limit), eq(task), eq(limit));
    order.verify(locks).lock(configuration);
    order.verifyNoMoreInteractions();
  }

  /** Quem corta e não toma a trava tenta mais uma vez, um minuto depois do novo prazo. */
  @Test
  void onlyACutThatDidNotGetTheLockIsRetriedAfterTheNewTerm() {
    cut(1);
    limited.lock(task(TASK));
    assertThat(retries).as("tomou a trava").isEmpty();

    when(locks.lock(any())).thenReturn(Optional.empty());
    cut(0);
    limited.lock(task(TASK));
    assertThat(retries).as("não cortou").isEmpty();

    cut(1);
    limited.lock(task(TASK));
    assertThat(retries).containsExactly("audit-anchor PT16M");
  }

  @Test
  void aFailedCutIsLoggedByItsClassAndTheLockIsStillTried() {
    when(jdbc.update(anyString(), any(), any(), any()))
        .thenThrow(new DataAccessResourceFailureException("secret detail"));
    assertThat(limited.lock(task(TASK))).containsSame(lock);

    assertThat(lines())
        .singleElement()
        .asString()
        .contains("scheduler lock limit failed: task=" + TASK)
        .contains("DataAccessResourceFailureException")
        .doesNotContain("secret detail");
    assertThat(count(TASK)).isZero();
  }
}
