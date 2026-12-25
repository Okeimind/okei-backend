package io.github.okeimind.ops.internal.jobs;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.PhasedJobHandler;
import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import io.github.okeimind.ops.internal.jobs.JobStore.StoredJob;
import io.github.okeimind.tenancy.TenantContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.mockito.Mockito;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;

/**
 * O {@link JobRunner} real com a fila e a transação simuladas, para os testes do relógio do lease e
 * do prazo padrão. O tratador não sobrescreve {@code prepareDeadline()} e anota cada fase.
 */
final class PhasedRuns {

  static final String TYPE = "test.phased-runs";
  static final Duration CALL = Duration.ofSeconds(10);
  static final Duration APPLY = Duration.ofSeconds(3);

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-03-02T12:00:00.500Z"), ZoneOffset.UTC);

  final UUID job = UUID.randomUUID();
  final JobStore store = mock(JobStore.class);
  final List<String> phases = new ArrayList<>();

  /** Prazos, em segundos, das transações pedidas pelo laço, na ordem. */
  final List<Integer> timeouts = new ArrayList<>();

  private final TenantContext tenants = mock(TenantContext.class, Mockito.CALLS_REAL_METHODS);

  PhasedRuns() {
    doAnswer(
            invocation -> {
              TransactionDefinition definition = invocation.getArgument(1);
              timeouts.add(definition.getTimeout());
              return invocation
                  .<TransactionCallback<?>>getArgument(2)
                  .doInTransaction(new SimpleTransactionStatus());
            })
        .when(tenants)
        .call(any(), any(), any());
  }

  /** Uma reivindicação que roda {@code whileClaiming} antes de devolver o job, e depois nenhuma. */
  void claimOnce(Runnable whileClaiming) {
    ClaimedJob claimed =
        new ClaimedJob(
            job, TYPE, UUID.randomUUID(), UUID.randomUUID(), "production", 1, UUID.randomUUID());
    when(store.claim(eq(TYPE), anyInt(), any()))
        .thenAnswer(invocation -> {
          whileClaiming.run();
          return List.of(claimed);
        })
        .thenReturn(List.of());
    when(store.find(job))
        .thenReturn(Optional.of(new StoredJob(TYPE, JobPayload.empty(), "running", 1, 8)));
    when(store.complete(any(), any())).thenReturn(true);
  }

  JobRunner runner(Duration lease, LongSupplier nanoTime) {
    return new JobRunner(
        store,
        tenants,
        List.of(new DefaultDeadlineHandler()),
        CLOCK,
        new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(2), 0.0, () -> 0.0),
        3,
        lease,
        nanoTime);
  }

  final class DefaultDeadlineHandler implements PhasedJobHandler<String, String> {

    @Override
    public String type() {
      return TYPE;
    }

    @Override
    public EphemeralValue<String> prepare(Job claimed) {
      phases.add("prepare");
      return EphemeralValue.of("value");
    }

    @Override
    public String call(Job claimed, EphemeralValue<String> value) {
      phases.add("call");
      return "accepted";
    }

    @Override
    public void apply(Job claimed, EphemeralValue<String> value, String result) {
      phases.add("apply");
    }

    @Override
    public Duration callDeadline() {
      return CALL;
    }

    @Override
    public Duration applyDeadline() {
      return APPLY;
    }
  }
}
