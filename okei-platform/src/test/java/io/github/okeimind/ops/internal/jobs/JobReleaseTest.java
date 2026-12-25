package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import io.github.okeimind.ops.internal.jobs.JobStore.StoredJob;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;

/**
 * A devolução do job reivindicado que não começou, sem banco: quem decide, a ordem e o registro.
 */
class JobReleaseTest {

  private static final String TYPE = "tests.single";
  private static final Duration DEADLINE = Duration.ofSeconds(60);
  private static final Duration RESERVE = Duration.ofSeconds(5);
  private static final int SWEEP = 20_000;

  private final JobStore store = mock(JobStore.class);
  private final RecordingTenants tenants = new RecordingTenants();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final AtomicLong elapsed = new AtomicLong();
  private final JobStop stop = new JobStop(DEADLINE, elapsed::get);
  private final List<UUID> handled = new ArrayList<>();

  /**
   * De quem começa e quem devolve ao mesmo tempo, só um recebe o job. As duas threads percorrem a
   * mesma lista lado a lado: numa barreira, cada uma acorda num momento, e uma troca em dois
   * passos, que dura nanossegundos, quase nunca apareceria.
   */
  @RepeatedTest(5)
  void startAndReleaseNeverBothWin() throws Exception {
    ClaimedJob job = claimed();
    List<JobClaim> claims = Stream.generate(() -> new JobClaim(job)).limit(SWEEP).toList();
    boolean[] started = new boolean[SWEEP];
    boolean[] released = new boolean[SWEEP];
    AtomicInteger loop = new AtomicInteger(-1);
    AtomicInteger stopping = new AtomicInteger(-1);
    try (ExecutorService other = Executors.newSingleThreadExecutor()) {
      Future<?> starting =
          other.submit(() -> {
            for (int i = 0; i < SWEEP; i++) {
              meet(loop, stopping, i);
              started[i] = claims.get(i).start();
            }
          });
      for (int i = 0; i < SWEEP; i++) {
        meet(stopping, loop, i);
        released[i] = claims.get(i).release();
      }
      starting.get(30, TimeUnit.SECONDS);
    }

    assertThat(IntStream.range(0, SWEEP).filter(i -> started[i] == released[i]))
        .as("jobs que as duas levaram, ou nenhuma")
        .isEmpty();
  }

  /** Espera a outra thread chegar ao mesmo passo. Cede o processador se ela demorar. */
  private static void meet(AtomicInteger mine, AtomicInteger theirs, int step) {
    mine.set(step);
    for (int spins = 0; theirs.get() < step; spins++) {
      if (spins < 10_000) {
        Thread.onSpinWait();
      } else {
        Thread.yield();
      }
    }
  }

  @Test
  void aClaimLeavesTheClaimedStateOnlyOnce() {
    JobClaim started = new JobClaim(claimed());
    assertThat(started.start()).isTrue();
    assertThat(started.start()).isFalse();
    assertThat(started.release()).isFalse();

    JobClaim released = new JobClaim(claimed());
    assertThat(released.release()).isTrue();
    assertThat(released.release()).isFalse();
    assertThat(released.start()).isFalse();
  }

  /** Os que cabem terminam, e só os outros são devolvidos, cada um no escopo da conta dele. */
  @Test
  void onlyTheJobsThatDidNotStartAreReleased() {
    List<ClaimedJob> batch = batch(5);
    JobRunner runner =
        runner(job -> {
          if (handled.size() == 2) {
            stop.request();
            elapsed.addAndGet(DEADLINE.toNanos());
          }
        });

    runner.drain(stop);
    tenants.scopes.clear();
    runner.releaseNotStarted(stop, RESERVE);
    runner.releaseNotStarted(stop, RESERVE);

    assertThat(handled).containsExactly(batch.get(0).id(), batch.get(1).id());
    for (ClaimedJob job : batch.subList(0, 2)) {
      verify(store, never()).release(job);
    }
    for (ClaimedJob job : batch.subList(2, 5)) {
      verify(store).release(job);
    }
    assertThat(tenants.scopes)
        .containsExactlyElementsOf(batch.subList(2, 5).stream().map(ClaimedJob::scope).toList());
    assertThat(tenants.timeouts).containsOnly(2);
    assertThat(releases("released")).isEqualTo(3);
  }

  /** O laço não chama o tratador do job que a parada já tomou. */
  @Test
  void theLoopSkipsTheJobAlreadyReleased() {
    List<ClaimedJob> batch = batch(3);
    JobRunner[] runner = new JobRunner[1];
    runner[0] = runner(job -> runner[0].releaseNotStarted(stop, RESERVE));

    runner[0].drain(stop);

    assertThat(handled).containsExactly(batch.getFirst().id());
    verify(store, never()).release(batch.getFirst());
    verify(store).release(batch.get(1));
    verify(store).release(batch.get(2));
  }

  /**
   * Uma recusa e uma falha não param as outras, e o registro não traz token, conta nem mensagem.
   */
  @Test
  void eachResultIsLoggedAndCountedWithoutSecrets() {
    List<ClaimedJob> batch = batch(3);
    when(store.release(batch.get(0))).thenReturn(false);
    when(store.release(batch.get(1))).thenThrow(new QueryTimeoutException("canary message"));
    JobRunner runner = runner(job -> {});
    stop.batch(batch.stream().map(JobClaim::new).toList());

    List<String> lines;
    try (RunnerLogs captured = RunnerLogs.start()) {
      runner.releaseNotStarted(stop, RESERVE);
      lines = captured.lines();
    }

    assertThat(lines)
        .filteredOn(line -> line.contains(id(batch, 0)))
        .hasSize(1)
        .first()
        .asString()
        .contains(TYPE, "refused");
    assertThat(lines)
        .filteredOn(line -> line.contains(id(batch, 1)))
        .hasSize(1)
        .first()
        .asString()
        .contains(TYPE, "failed", QueryTimeoutException.class.getName());
    assertThat(lines)
        .filteredOn(line -> line.contains(id(batch, 2)))
        .hasSize(1)
        .first()
        .asString()
        .contains(TYPE, "released");
    for (ClaimedJob job : batch) {
      assertThat(String.join("\n", lines))
          .doesNotContain(
              job.leaseToken().toString(),
              job.accountId().toString(),
              job.organizationId().toString(),
              "canary message");
    }
    assertThat(releases("refused")).isEqualTo(1);
    assertThat(releases("failed")).isEqualTo(1);
    assertThat(releases("released")).isEqualTo(1);
    assertThat(registry.getMeters())
        .extracting(Meter::getId)
        .allSatisfy(id ->
            assertThat(id.getTags())
                .extracting(tag -> tag.getKey())
                .containsExactly("result", "type"));
  }

  /** Com a reserva gasta, o banco nem é chamado: a parada não passa do prazo da fase. */
  @Test
  void whatDoesNotFitInTheReserveIsNotTried() {
    List<ClaimedJob> batch = batch(4);
    AtomicLong clock = new AtomicLong();
    when(store.release(any()))
        .thenAnswer(invocation -> {
          clock.addAndGet(Duration.ofSeconds(2).toNanos());
          return true;
        });
    JobRunner runner = runner(job -> {}, clock::get);
    stop.batch(batch.stream().map(JobClaim::new).toList());

    runner.releaseNotStarted(stop, Duration.ofSeconds(3));

    verify(store).release(batch.get(0));
    verify(store).release(batch.get(1));
    verify(store, never()).release(batch.get(2));
    verify(store, never()).release(batch.get(3));
    assertThat(tenants.timeouts).containsExactly(2, 1);
    assertThat(releases("released")).isEqualTo(2);
    assertThat(releases("failed")).isEqualTo(2);
  }

  /** A parada em que todo job reivindicado começou não chama o banco. */
  @Test
  void withNothingToReleaseTheDatabaseIsNotCalled() {
    batch(2);
    JobRunner runner = runner(job -> {});
    runner.releaseNotStarted(stop, RESERVE);
    runner.drain(stop);
    tenants.scopes.clear();

    runner.releaseNotStarted(stop, RESERVE);

    assertThat(tenants.scopes).isEmpty();
    verify(store, never()).release(any());
    assertThat(registry.getMeters()).isEmpty();
  }

  /** O pool sem conexão livre: a parada desiste em um segundo, e tenta o job seguinte. */
  @Test
  void theWaitForAConnectionIsShort() {
    List<ClaimedJob> batch = batch(2);
    CountDownLatch connection = new CountDownLatch(1);
    tenants.beforeOpening =
        scope -> {
          if (scope.equals(batch.getFirst().scope())) {
            awaitQuietly(connection);
          }
        };
    stop.batch(batch.stream().map(JobClaim::new).toList());

    long startedAt = System.nanoTime();
    runner(job -> {}).releaseNotStarted(stop, Duration.ofSeconds(30));
    connection.countDown();

    assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(8));
    verify(store, never()).release(batch.get(0));
    verify(store).release(batch.get(1));
    assertThat(releases("failed")).isEqualTo(1);
    assertThat(releases("released")).isEqualTo(1);
  }

  /** O banco que parou de responder no meio da consulta não prende a parada. */
  @Test
  void aFrozenDatabaseDoesNotHoldTheStop() {
    List<ClaimedJob> batch = batch(2);
    CountDownLatch thawed = new CountDownLatch(1);
    when(store.release(batch.getFirst()))
        .thenAnswer(invocation -> {
          awaitIgnoringInterruption(thawed);
          return true;
        });
    stop.batch(batch.stream().map(JobClaim::new).toList());

    long startedAt = System.nanoTime();
    runner(job -> {}).releaseNotStarted(stop, Duration.ofSeconds(30));
    thawed.countDown();

    assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(12));
    assertThat(releases("failed")).isEqualTo(1);
    assertThat(releases("released")).isEqualTo(1);
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      throw new IllegalStateException("interrupted");
    }
  }

  private static void awaitIgnoringInterruption(CountDownLatch latch) {
    while (true) {
      try {
        latch.await(30, TimeUnit.SECONDS);
        return;
      } catch (InterruptedException e) {
        // O socket parado também não atende à interrupção.
      }
    }
  }

  private double releases(String result) {
    Counter counter =
        registry.find(JobReleaser.METRIC).tags("type", TYPE, "result", result).counter();
    return counter == null ? 0 : counter.count();
  }

  private static String id(List<ClaimedJob> batch, int index) {
    return batch.get(index).id().toString();
  }

  /** Lote que a próxima reivindicação devolve, uma vez. */
  private List<ClaimedJob> batch(int size) {
    List<ClaimedJob> batch = new ArrayList<>();
    for (int i = 0; i < size; i++) {
      batch.add(claimed());
    }
    when(store.claim(eq(TYPE), anyInt(), any())).thenReturn(batch, List.of());
    when(store.find(any()))
        .thenReturn(Optional.of(new StoredJob(TYPE, JobPayload.empty(), "running", 1, 3)));
    when(store.complete(any(), any())).thenReturn(true);
    when(store.release(any())).thenReturn(true);
    return batch;
  }

  private static ClaimedJob claimed() {
    return new ClaimedJob(
        UUID.randomUUID(),
        TYPE,
        UUID.randomUUID(),
        UUID.randomUUID(),
        "production",
        1,
        UUID.randomUUID());
  }

  private JobRunner runner(Consumer<Job> work) {
    return runner(work, System::nanoTime);
  }

  private JobRunner runner(Consumer<Job> work, LongSupplier nanoTime) {
    JobHandler handler =
        new JobHandler() {
          @Override
          public String type() {
            return TYPE;
          }

          @Override
          public void handle(Job job) {
            handled.add(job.id());
            work.accept(job);
          }
        };
    return new JobRunner(
        store,
        tenants,
        List.of(handler),
        Clock.systemUTC(),
        new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(2), 0.0, () -> 0.0),
        10,
        Duration.ofMinutes(1),
        nanoTime,
        registry);
  }

  /** Contexto de tenant sem banco, que anota o escopo e o prazo de cada transação. */
  private static final class RecordingTenants implements TenantContext {
    private final List<TenantScope> scopes = new CopyOnWriteArrayList<>();
    private final List<Integer> timeouts = new CopyOnWriteArrayList<>();
    private volatile Consumer<TenantScope> beforeOpening = scope -> {};

    @Override
    public <T extends @Nullable Object> T call(TenantScope scope, TransactionCallback<T> work) {
      beforeOpening.accept(scope);
      scopes.add(scope);
      return work.doInTransaction(new SimpleTransactionStatus());
    }

    @Override
    public <T extends @Nullable Object> T call(
        TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
      timeouts.add(transaction.getTimeout());
      return call(scope, work);
    }

    @Override
    public TenantScope currentScope() {
      throw new UnsupportedOperationException("not used by the job runner");
    }

    @Override
    public <T extends @Nullable Object> T switchScope(TenantScope scope, Supplier<T> work) {
      throw new UnsupportedOperationException("not used by the job runner");
    }
  }
}
