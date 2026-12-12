package io.github.okeimind.ops.internal.jobs;

import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.JobQueue;
import io.github.okeimind.ops.JobTenant;
import io.github.okeimind.shared.UuidV7Generator;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Grava o job na tabela {@code job}, na transação de quem chama. */
public class JdbcJobQueue implements JobQueue {

  private final JobStore store;
  private final UuidV7Generator ids;
  private final Clock clock;
  private final int maxAttempts;

  public JdbcJobQueue(JobStore store, UuidV7Generator ids, Clock clock, int maxAttempts) {
    this.store = store;
    this.ids = ids;
    this.clock = clock;
    this.maxAttempts = maxAttempts;
  }

  @Override
  public UUID enqueue(JobTenant tenant, String type, JobPayload payload) {
    Objects.requireNonNull(tenant, "tenant");
    Objects.requireNonNull(payload, "payload");
    if (type == null || !TYPE_FORMAT.matcher(type).matches()) {
      throw new IllegalArgumentException("invalid job type");
    }
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("enqueue needs an open transaction with a tenant context");
    }
    UUID id = ids.next();
    Instant now = clock.instant();
    store.insert(id, tenant, type, payload, maxAttempts, now, now);
    return id;
  }
}
