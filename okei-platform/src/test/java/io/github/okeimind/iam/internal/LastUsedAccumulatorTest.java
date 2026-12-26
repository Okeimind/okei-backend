package io.github.okeimind.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.iam.LastUsedWriter;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.iam.TestActors;
import io.github.okeimind.tenancy.TenantScope;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.transaction.CannotCreateTransactionException;

/** O maior instante por credencial, uma gravação por rodada e nenhuma espera na anotação. */
class LastUsedAccumulatorTest {

  private static final Instant NOW = Instant.parse("2026-05-04T10:00:00Z");
  private static final UUID ORGANIZATION = UUID.randomUUID();
  private static final TenantScope ORG = TenantScope.org("production", ORGANIZATION);

  /** Trava de teste, não critério de desempenho: a corrida leva muito menos. */
  private static final Duration LIMIT = Duration.ofSeconds(20);

  private static final int THREADS = 64;
  private static final int CREDENTIALS = 8;
  private static final int PER_THREAD = 8_192;
  private static final int ROUNDS = 3;

  /** Pares de usos seguidos, cada par esperado na gravação antes do próximo. */
  private static final int PAIRS = 100_000;

  /** Depois disto, o uso que não chegou à gravação conta como perdido. */
  private static final Duration LOST = Duration.ofSeconds(5);

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  private record Write(TenantScope scope, UUID credentialId, Instant lastUsed) {}

  /** Grava em memória, com o {@code greatest} da linha, e guarda cada chamada. */
  private static final class Rows implements LastUsedWriter {

    final Map<UUID, Instant> values = new ConcurrentHashMap<>();
    final List<Write> writes = new ArrayList<>();

    @Override
    public synchronized boolean write(TenantScope scope, UUID credentialId, Instant lastUsed) {
      writes.add(new Write(scope, credentialId, lastUsed));
      values.merge(credentialId, lastUsed, (a, b) -> a.isBefore(b) ? b : a);
      return true;
    }
  }

  private static RequestActor accountActor() {
    return TestActors.of(
        UUID.randomUUID(),
        TenantScope.account("production", ORGANIZATION, UUID.randomUUID()),
        null,
        Set.of("envelopes:read"));
  }

  private double writes(String result) {
    return registry.get(LastUsedAccumulator.WRITES).tag("result", result).counter().count();
  }

  @Test
  void manyRequestsOfACredentialMakeOneWriteWithTheGreatestInstant() {
    Rows rows = new Rows();
    LastUsedAccumulator accumulator = new LastUsedAccumulator(rows, registry);
    RequestActor actor = accountActor();

    for (int i = 0; i < 100; i++) {
      accumulator.authenticated(actor, NOW.plusSeconds(i == 40 ? 500 : i));
    }
    assertThat(rows.writes).as("a anotação não grava").isEmpty();

    accumulator.flush();
    assertThat(rows.writes)
        .containsExactly(new Write(actor.scope(), actor.credentialId(), NOW.plusSeconds(500)));
    assertThat(writes("written")).isEqualTo(1);

    accumulator.flush();
    assertThat(rows.writes).as("sem uso novo, nada a gravar").hasSize(1);
  }

  /** A linha da credencial de organização só aparece no escopo {@code org}. */
  @Test
  void theWriteUsesTheScopeOfTheCredentialAndNotTheOneOfTheRequest() {
    Rows rows = new Rows();
    LastUsedAccumulator accumulator = new LastUsedAccumulator(rows, registry);
    UUID credential = UUID.randomUUID();
    UUID target = UUID.randomUUID();
    Set<String> scopes = Set.of("envelopes:read");
    accumulator.authenticated(TestActors.of(credential, ORG, null, scopes), NOW);
    accumulator.authenticated(
        TestActors.of(
            credential, TenantScope.account("production", ORGANIZATION, target), target, scopes),
        NOW.plusSeconds(3));

    accumulator.flush();

    assertThat(rows.writes).containsExactly(new Write(ORG, credential, NOW.plusSeconds(3)));
  }

  @ParameterizedTest
  @CsvSource({
    "2026-05-04T10:00:00Z,           2026-05-04T10:00:00Z",
    "2026-05-04T10:00:00.500Z,       2026-05-04T10:00:00.500Z",
    "2026-05-04T10:00:00.123456Z,    2026-05-04T10:00:00.123456Z",
    "2026-05-04T10:00:00.123456999Z, 2026-05-04T10:00:00.123456Z"
  })
  void theInstantIsTruncatedToTheDatabasePrecision(Instant used, Instant written) {
    Rows rows = new Rows();
    LastUsedAccumulator accumulator = new LastUsedAccumulator(rows, registry);
    RequestActor actor = accountActor();

    accumulator.authenticated(actor, used);
    accumulator.flush();

    assertThat(rows.values).containsEntry(actor.credentialId(), written);
  }

  // Falhas

  @Test
  void aLockedRowIsPostponedAndTheOthersAreWritten() {
    RequestActor locked = accountActor();
    RequestActor free = accountActor();
    AtomicBoolean held = new AtomicBoolean(true);
    Rows rows = new Rows();
    LastUsedAccumulator accumulator =
        new LastUsedAccumulator(
            (scope, id, at) -> {
              if (held.get() && id.equals(locked.credentialId())) {
                throw new CannotAcquireLockException("lock");
              }
              return rows.write(scope, id, at);
            },
            registry);
    accumulator.authenticated(locked, NOW);
    accumulator.authenticated(free, NOW);

    accumulator.flush();
    assertThat(rows.values).containsOnlyKeys(free.credentialId());
    assertThat(writes("postponed")).isEqualTo(1);

    held.set(false);
    accumulator.flush();
    assertThat(rows.values).containsEntry(locked.credentialId(), NOW);
    assertThat(writes("written")).isEqualTo(2);
  }

  /** O uso anotado durante a gravação que falha não é trocado pelo mais antigo, que volta. */
  @Test
  void aPostponedWriteDoesNotReplaceALaterUse() {
    RequestActor actor = accountActor();
    Rows rows = new Rows();
    LastUsedAccumulator[] holder = new LastUsedAccumulator[1];
    AtomicBoolean first = new AtomicBoolean(true);
    holder[0] =
        new LastUsedAccumulator(
            (scope, id, at) -> {
              if (first.getAndSet(false)) {
                holder[0].authenticated(actor, NOW.plusSeconds(9));
                throw new CannotAcquireLockException("lock");
              }
              return rows.write(scope, id, at);
            },
            registry);
    holder[0].authenticated(actor, NOW);

    holder[0].flush();
    holder[0].flush();

    assertThat(rows.values).containsEntry(actor.credentialId(), NOW.plusSeconds(9));
  }

  @Test
  void withoutADatabaseTheRoundStopsAtTheFirstFailureAndNothingIsLost() {
    List<UUID> attempts = new ArrayList<>();
    AtomicBoolean down = new AtomicBoolean(true);
    Rows rows = new Rows();
    LastUsedAccumulator accumulator =
        new LastUsedAccumulator(
            (scope, id, at) -> {
              if (down.get()) {
                attempts.add(id);
                throw new CannotCreateTransactionException("no connection");
              }
              return rows.write(scope, id, at);
            },
            registry);
    for (int i = 0; i < 5; i++) {
      accumulator.authenticated(accountActor(), NOW);
    }

    accumulator.flush();
    assertThat(attempts).hasSize(1);

    down.set(false);
    accumulator.flush();
    assertThat(rows.values).hasSize(5);
  }

  @Test
  void aCredentialTheScopeDoesNotSeeIsCountedAndNotTriedAgain() {
    List<UUID> attempts = new ArrayList<>();
    LastUsedAccumulator accumulator =
        new LastUsedAccumulator(
            (scope, id, at) -> {
              attempts.add(id);
              return false;
            },
            registry);
    accumulator.authenticated(accountActor(), NOW);

    accumulator.flush();
    accumulator.flush();

    assertThat(attempts).hasSize(1);
    assertThat(writes("missing")).isEqualTo(1);
  }

  // Volume

  /**
   * Cada uso precisa chegar à gravação antes do seguinte, para a perda de um só aparecer: no teste
   * de volume, ela só aparece quando cai no maior de todos. O segundo uso de cada par chega
   * enquanto a rodada retira o primeiro.
   */
  @Test
  void aUseNotedWhileTheRoundTakesThePreviousOneIsWritten() throws Exception {
    RequestActor actor = accountActor();
    Rows rows = new Rows();
    LastUsedAccumulator accumulator = new LastUsedAccumulator(rows, registry);
    AtomicBoolean done = new AtomicBoolean();
    ExecutorService thread = Executors.newSingleThreadExecutor();
    try {
      Future<?> flusher =
          thread.submit(() -> {
            while (!done.get()) {
              accumulator.flush();
            }
          });
      for (int pair = 1; pair <= PAIRS; pair++) {
        Instant last = NOW.plusMillis(2L * pair + 1);
        accumulator.authenticated(actor, NOW.plusMillis(2L * pair));
        accumulator.authenticated(actor, last);

        assertThat(written(rows, actor, last)).as("par %d", pair).isTrue();
      }
      done.set(true);
      flusher.get(LIMIT.toSeconds(), TimeUnit.SECONDS);
    } finally {
      done.set(true);
      thread.shutdownNow();
      assertThat(thread.awaitTermination(LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    }
  }

  private static boolean written(Rows rows, RequestActor actor, Instant expected) {
    long deadline = System.nanoTime() + LOST.toNanos();
    while (!expected.equals(rows.values.get(actor.credentialId()))) {
      if (System.nanoTime() > deadline) {
        return false;
      }
      Thread.onSpinWait();
    }
    return true;
  }

  /** Os instantes de cada thread, por credencial, sorteados com semente fixa. */
  private static int[][] offsets(int round) {
    Random random = new Random(3_500 + round);
    int[][] offsets = new int[THREADS][PER_THREAD];
    for (int[] ofThread : offsets) {
      for (int i = 0; i < PER_THREAD; i++) {
        ofThread[i] = random.nextInt(1_000_000_000);
      }
    }
    return offsets;
  }

  /**
   * 524.288 anotações por rodada, de 64 threads sobre 8 credenciais. Na primeira metade uma
   * gravação fica presa até as anotações acabarem; na segunda, as gravações correm junto. O máximo
   * esperado é calculado antes, sem concorrência.
   */
  @Test
  void concurrentUsesNeverLoseTheGreatestInstantNorWaitForAWrite() throws Exception {
    List<RequestActor> actors = new ArrayList<>();
    for (int i = 0; i < CREDENTIALS; i++) {
      actors.add(accountActor());
    }
    for (int round = 0; round < ROUNDS; round++) {
      int[][] offsets = offsets(round);
      Map<UUID, Instant> expected = new HashMap<>();
      for (int[] ofThread : offsets) {
        for (int i = 0; i < PER_THREAD; i++) {
          expected.merge(
              actors.get(i % CREDENTIALS).credentialId(),
              NOW.plusNanos(ofThread[i] * 1_000L),
              (a, b) -> a.isBefore(b) ? b : a);
        }
      }

      assertThat(race(actors, offsets)).isEqualTo(expected);
    }
  }

  private Map<UUID, Instant> race(List<RequestActor> actors, int[][] offsets) throws Exception {
    Rows rows = new Rows();
    CountDownLatch writing = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    LastUsedAccumulator accumulator =
        new LastUsedAccumulator(
            (scope, id, at) -> {
              writing.countDown();
              await(release);
              return rows.write(scope, id, at);
            },
            new SimpleMeterRegistry());
    accumulator.authenticated(actors.getFirst(), NOW);
    AtomicBoolean done = new AtomicBoolean();
    ExecutorService threads = Executors.newFixedThreadPool(THREADS + 1);
    try {
      Future<?> flusher =
          threads.submit(() -> {
            while (!done.get()) {
              accumulator.flush();
            }
          });
      assertThat(writing.await(LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

      long start = System.nanoTime();
      annotate(threads, accumulator, actors, offsets, 0, PER_THREAD / 2);
      assertThat(Duration.ofNanos(System.nanoTime() - start))
          .as("anotações com uma gravação presa")
          .isLessThan(LIMIT);
      release.countDown();
      annotate(threads, accumulator, actors, offsets, PER_THREAD / 2, PER_THREAD);
      done.set(true);
      flusher.get(LIMIT.toSeconds(), TimeUnit.SECONDS);
    } finally {
      done.set(true);
      release.countDown();
      threads.shutdownNow();
      assertThat(threads.awaitTermination(LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    }
    accumulator.flush();
    return rows.values;
  }

  private static void annotate(
      ExecutorService threads,
      LastUsedAccumulator accumulator,
      List<RequestActor> actors,
      int[][] offsets,
      int from,
      int to)
      throws Exception {
    List<Future<?>> running = new ArrayList<>();
    for (int[] ofThread : offsets) {
      running.add(
          threads.submit(() -> {
            for (int i = from; i < to; i++) {
              accumulator.authenticated(
                  actors.get(i % CREDENTIALS), NOW.plusNanos(ofThread[i] * 1_000L));
            }
          }));
    }
    for (Future<?> thread : running) {
      thread.get(LIMIT.toSeconds(), TimeUnit.SECONDS);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(LIMIT.toSeconds() * 2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
