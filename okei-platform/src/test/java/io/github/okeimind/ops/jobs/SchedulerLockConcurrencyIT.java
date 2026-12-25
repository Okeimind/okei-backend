package io.github.okeimind.ops.jobs;

import static io.github.okeimind.ops.jobs.SchedulerLockFixture.task;
import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.internal.jobs.SchedulerLocks;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O corte com o detentor da trava ainda rodando: ele continua protegido, e nenhuma outra instância
 * entra por causa do corte.
 */
@Testcontainers
class SchedulerLockConcurrencyIT {

  private static final Duration TERM = Duration.ofMinutes(10);
  private static final Duration AHEAD = Duration.ofDays(30);
  private static final int ROUNDS = 10;
  private static final int INSTANCES = 4;

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final List<HikariDataSource> POOLS = new ArrayList<>();
  private static SchedulerLockFixture locks;

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final String name = "test-" + UUID.randomUUID();

  @BeforeAll
  static void start() throws SQLException {
    locks = new SchedulerLockFixture(MigratedPostgres.migrate(POSTGRES));
    for (String zone :
        List.of("America/Sao_Paulo", "Asia/Tokyo", "UTC", "Pacific/Auckland", "Europe/Lisbon")) {
      POOLS.add(locks.pool(zone));
    }
    assertThat(POOLS).as("as instâncias e o detentor").hasSize(INSTANCES + 1);
  }

  @AfterAll
  static void stop() {
    POOLS.forEach(HikariDataSource::close);
  }

  private LockProvider instance(int number) {
    return SchedulerLocks.jdbc(POOLS.get(number), Clock.systemUTC(), registry, (task, delay) -> {});
  }

  private double cuts() {
    return registry.get(SchedulerLocks.LIMITED_METRIC).tag("task", name).counter().count();
  }

  @Test
  void theHolderThatTookTheLockWithAFastClockStaysProtected() throws Exception {
    SimpleLock running = instance(0).lock(task(name, TERM)).orElseThrow();
    String holder = locks.row(name).lockedBy();
    locks.until(name, AHEAD);

    LockProvider second = instance(1);
    for (int attempt = 0; attempt < 5; attempt++) {
      assertThat(second.lock(task(name, TERM))).as("tentativa %s", attempt).isEmpty();
    }

    assertThat(locks.row(name).lockUntil()).isAfter(locks.now().plus(TERM.dividedBy(2)));
    assertThat(locks.row(name).lockedBy()).isEqualTo(holder);
    assertThat(cuts()).isEqualTo(1);

    running.unlock();
    assertThat(second.lock(task(name, TERM))).as("o detentor terminou").isPresent();
  }

  @Test
  void aHolderWithTheRightClockIsNeverCut() throws Exception {
    assertThat(instance(0).lock(task(name, TERM))).isPresent();
    SchedulerLockFixture.Row taken = locks.row(name);

    for (int attempt = 0; attempt < 20; attempt++) {
      assertThat(instance(1).lock(task(name, TERM))).isEmpty();
    }

    assertThat(locks.row(name)).isEqualTo(taken);
    assertThat(cuts()).isZero();
  }

  /**
   * As duas disparam juntas: a primeira toma a trava depois do início da transação do corte da
   * segunda e antes do comando dele. A trava é legítima, e o corte não a toca.
   */
  @Test
  void aLockTakenBetweenTheStartOfTheCutAndItsCommandIsNotCut() throws Exception {
    LockProvider first = instance(0);
    AtomicBoolean taken = new AtomicBoolean();
    LockProvider second =
        SchedulerLocks.jdbc(
            new BeforeTheCut(
                POOLS.get(1),
                () -> {
                  if (taken.compareAndSet(false, true)) {
                    Thread.sleep(50);
                    assertThat(first.lock(task(name, TERM))).isPresent();
                  }
                }),
            Clock.systemUTC(),
            registry,
            (task, delay) -> {});

    assertThat(second.lock(task(name, TERM))).isEmpty();

    assertThat(taken).as("a primeira tomou a trava no meio do corte").isTrue();
    SchedulerLockFixture.Row row = locks.row(name);
    assertThat(row.lockUntil()).isEqualTo(row.lockedAt().plus(TERM));
    assertThat(cuts()).isZero();
  }

  /** Com o detentor rodando, ninguém entra; quando ele termina, entra um só. */
  @ParameterizedTest
  @ValueSource(ints = {2, INSTANCES})
  void instancesTryingTogetherNeverRunTheTaskAtTheSameTime(int instances) throws Exception {
    LockProvider holder = instance(INSTANCES);
    List<LockProvider> providers = new ArrayList<>();
    for (int number = 0; number < instances; number++) {
      providers.add(instance(number));
    }
    try (ExecutorService threads = Executors.newFixedThreadPool(instances)) {
      for (int round = 1; round <= ROUNDS; round++) {
        SimpleLock running = holder.lock(task(name, TERM)).orElseThrow();
        locks.until(name, AHEAD);

        assertThat(together(threads, providers)).as("rodada %s, detentor rodando", round).isEmpty();
        assertThat(cuts()).as("um corte por rodada").isEqualTo(round);

        running.unlock();
        List<SimpleLock> entered = together(threads, providers);
        assertThat(entered).as("rodada %s, trava solta", round).hasSize(1);
        entered.getFirst().unlock();
      }
    }
  }

  /** Todas tentam no mesmo instante; as travas tomadas ficam com quem as tomou. */
  private List<SimpleLock> together(ExecutorService threads, List<LockProvider> providers)
      throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(providers.size());
    List<Future<Optional<SimpleLock>>> attempts = new ArrayList<>();
    for (LockProvider provider : providers) {
      attempts.add(
          threads.submit(() -> {
            barrier.await(30, TimeUnit.SECONDS);
            return provider.lock(task(name, TERM));
          }));
    }
    List<SimpleLock> taken = new ArrayList<>();
    for (Future<Optional<SimpleLock>> attempt : attempts) {
      attempt.get(1, TimeUnit.MINUTES).ifPresent(taken::add);
    }
    return taken;
  }

  @FunctionalInterface
  private interface Step {
    void run() throws Exception;
  }

  /** Roda o passo quando a conexão vai preparar o comando do corte, com a transação já aberta. */
  private static final class BeforeTheCut extends DelegatingDataSource {

    private final Step step;

    BeforeTheCut(HikariDataSource pool, Step step) {
      super(pool);
      this.step = step;
    }

    @Override
    public Connection getConnection() throws SQLException {
      Connection connection = super.getConnection();
      return (Connection)
          Proxy.newProxyInstance(
              getClass().getClassLoader(),
              new Class<?>[] {Connection.class},
              (proxy, method, arguments) -> {
                if (method.getName().equals("prepareStatement")
                    && arguments[0].toString().contains("AND lock_until >")) {
                  step.run();
                }
                Callable<Object> call = () -> method.invoke(connection, arguments);
                try {
                  return call.call();
                } catch (InvocationTargetException e) {
                  throw e.getCause();
                }
              });
    }
  }
}
