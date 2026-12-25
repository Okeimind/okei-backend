package io.github.okeimind.ops.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.jobs.QueueSessions.Claim;
import io.github.okeimind.ops.jobs.QueueSessions.State;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A devolução contra a reivindicação do lease vencido. O gabarito são os retornos que os clientes
 * viram: nenhuma leitura do banco no meio da carga entra na conta.
 */
@Testcontainers
class JobReleaseConcurrencyIT {

  private static final int THREADS = 16;
  private static final int RECLAIMERS = 4;
  private static final int JOBS = 200;
  private static final int PAIRS = 20_000;

  /** Perto do mínimo que a reivindicação aceita: boa parte vence antes da devolução. */
  private static final String SHORT_LEASE = "2 milliseconds";

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static QueueSessions queue;

  @BeforeAll
  static void start() throws SQLException {
    queue = new QueueSessions(POSTGRES);
  }

  @AfterAll
  static void close() throws SQLException {
    if (queue != null) {
      queue.close();
    }
  }

  @RepeatedTest(3)
  void theAttemptsAreTheClaimsMinusTheReleasesThatReturnedTrue(RepetitionInfo round)
      throws Exception {
    String type = "tests.hot-" + round.getCurrentRepetition();
    Set<UUID> hot = new HashSet<>();
    for (int i = 0; i < JOBS; i++) {
      hot.add(queue.enqueue(type, 0, null));
    }
    Queue<Claim> claims = new ConcurrentLinkedQueue<>();
    Queue<Claim> released = new ConcurrentLinkedQueue<>();
    AtomicInteger refused = new AtomicInteger();
    AtomicInteger pairs = new AtomicInteger();
    AtomicBoolean finished = new AtomicBoolean();
    // O último job de cada thread, à vista das outras: o mesmo token é devolvido por duas sessões.
    AtomicReferenceArray<Claim> latest = new AtomicReferenceArray<>(THREADS);

    try (ExecutorService executor = Executors.newFixedThreadPool(THREADS + RECLAIMERS)) {
      CyclicBarrier together = new CyclicBarrier(THREADS + RECLAIMERS);
      List<Future<?>> releasing = new ArrayList<>();
      for (int i = 0; i < THREADS; i++) {
        int self = i;
        releasing.add(
            executor.submit(() -> {
              try (Connection worker = queue.worker()) {
                together.await(60, TimeUnit.SECONDS);
                while (pairs.get() < PAIRS) {
                  for (Claim claim : QueueSessions.claim(worker, type, 1, SHORT_LEASE)) {
                    claims.add(claim);
                    latest.set(self, claim);
                    Claim ofANeighbour = latest.get((self + 1) % THREADS);
                    if (ofANeighbour != null) {
                      release(worker, ofANeighbour, released, refused);
                    }
                    release(worker, claim, released, refused);
                    pairs.incrementAndGet();
                  }
                }
              }
              return null;
            }));
      }
      List<Future<?>> reclaiming = new ArrayList<>();
      for (int i = 0; i < RECLAIMERS; i++) {
        reclaiming.add(
            executor.submit(() -> {
              try (Connection worker = queue.worker()) {
                together.await(60, TimeUnit.SECONDS);
                while (!finished.get()) {
                  claims.addAll(QueueSessions.claim(worker, type, 5, SHORT_LEASE));
                }
              }
              return null;
            }));
      }
      try {
        for (Future<?> future : releasing) {
          future.get(5, TimeUnit.MINUTES);
        }
      } finally {
        finished.set(true);
      }
      for (Future<?> future : reclaiming) {
        future.get(1, TimeUnit.MINUTES);
      }
    }

    assertThat(released).as("a carga devolveu").isNotEmpty();
    assertThat(refused).as("a carga também recusou").hasPositiveValue();
    assertThat(released).as("cada token devolve no máximo uma vez").doesNotHaveDuplicates();
    Map<UUID, Integer> expected = new HashMap<>();
    Map<UUID, Set<UUID>> open = new HashMap<>();
    for (Claim claim : claims) {
      expected.merge(claim.job(), 1, Integer::sum);
      open.computeIfAbsent(claim.job(), job -> new HashSet<>()).add(claim.token());
    }
    for (Claim claim : released) {
      expected.merge(claim.job(), -1, Integer::sum);
      open.getOrDefault(claim.job(), Set.of()).remove(claim.token());
    }
    assertThat(expected.keySet()).isSubsetOf(hot);
    for (UUID job : hot) {
      State state = queue.state(job);
      assertThat(state.attempts()).isEqualTo(expected.getOrDefault(job, 0));
      if (state.status().equals("running")) {
        assertThat(open.get(job))
            .as("o token da linha é de uma reivindicação em aberto")
            .contains(state.token());
      } else {
        assertThat(state.status()).isEqualTo("pending");
        assertThat(state.token()).isNull();
      }
    }
    drain(type, hot);
  }

  private static void release(
      Connection worker, Claim claim, Queue<Claim> released, AtomicInteger refused)
      throws SQLException {
    if (QueueSessions.release(worker, claim.job(), claim.token())) {
      released.add(claim);
    } else {
      refused.incrementAndGet();
    }
  }

  /** Nenhum job se perde: vencidos os leases, cada um termina uma vez. */
  private static void drain(String type, Set<UUID> hot) throws SQLException {
    queue.update(
        "UPDATE public.job SET lease_until = clock_timestamp() - interval '1 second'"
            + " WHERE status = 'running' AND type = '"
            + type
            + "'");
    List<UUID> done = new ArrayList<>();
    try (Connection worker = queue.worker()) {
      for (Claim claim : QueueSessions.claim(worker, type, 1000, "5 minutes")) {
        assertThat(QueueSessions.complete(worker, claim)).isTrue();
        done.add(claim.job());
      }
      assertThat(QueueSessions.claim(worker, type, 1000, "5 minutes")).isEmpty();
    }
    assertThat(done).containsExactlyInAnyOrderElementsOf(hot);
  }

  /** A devolução chega antes: enquanto ela não confirma, a outra sessão pula a linha. */
  @Test
  void theReleaseThatComesFirstLetsTheNextClaimHaveTheSameAttempt() throws Exception {
    String type = "tests.release-first";
    UUID job = queue.enqueue(type, 0, null);
    try (Connection first = queue.worker();
        Connection second = queue.worker()) {
      Claim old = QueueSessions.claimOne(first, type);
      queue.expireLease(job);
      first.setAutoCommit(false);
      QueueSessions.openContext(first, "account", QueueSessions.ACCOUNT);
      assertThat(QueueSessions.call(first, "release_job(?, ?)", job, old.token())).isTrue();

      assertThat(QueueSessions.claim(second, type, 1, "5 minutes")).isEmpty();
      first.commit();

      Claim current = QueueSessions.claimOne(second, type);
      assertThat(current.attempt()).isEqualTo(1);
      assertThat(queue.state(job)).isEqualTo(new State("running", 1, current.token()));
    }
  }

  /** A reivindicação chega antes: a devolução espera a linha e não muda nada. */
  @Test
  void theClaimThatComesFirstRefusesTheRelease() throws Exception {
    String type = "tests.claim-first";
    UUID job = queue.enqueue(type, 0, null);
    try (Connection first = queue.worker();
        Connection second = queue.worker();
        ExecutorService executor = Executors.newSingleThreadExecutor()) {
      Claim old = QueueSessions.claimOne(first, type);
      queue.expireLease(job);
      int pid = QueueSessions.backendPid(first);
      second.setAutoCommit(false);
      Claim current = QueueSessions.claimOne(second, type);

      Future<Boolean> releasing =
          executor.submit(() -> QueueSessions.release(first, job, old.token()));
      queue.awaitLockWait(pid);
      second.commit();

      assertThat(releasing.get(30, TimeUnit.SECONDS)).isFalse();
      assertThat(queue.state(job)).isEqualTo(new State("running", 2, current.token()));
    }
  }

  /** Duas devoluções do mesmo token: a segunda espera a primeira e não tira outra tentativa. */
  @Test
  void twoReleasesOfTheSameTokenTakeOneAttempt() throws Exception {
    String type = "tests.release-twice";
    UUID job = queue.enqueue(type, 3, null);
    try (Connection first = queue.worker();
        Connection second = queue.worker();
        ExecutorService executor = Executors.newSingleThreadExecutor()) {
      Claim claim = QueueSessions.claimOne(first, type);
      int pid = QueueSessions.backendPid(second);
      first.setAutoCommit(false);
      QueueSessions.openContext(first, "account", QueueSessions.ACCOUNT);
      assertThat(QueueSessions.call(first, "release_job(?, ?)", job, claim.token())).isTrue();

      Future<Boolean> releasing =
          executor.submit(() -> QueueSessions.release(second, job, claim.token()));
      queue.awaitLockWait(pid);
      first.commit();

      assertThat(releasing.get(30, TimeUnit.SECONDS)).isFalse();
      assertThat(queue.state(job)).isEqualTo(new State("pending", 3, null));
    }
  }
}
