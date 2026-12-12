package io.github.okeimind.ops;

import java.util.Objects;
import java.util.UUID;

/**
 * Job entregue ao {@link JobHandler}. {@code attempt} começa em 1 e conta também as execuções
 * interrompidas por lease vencido.
 */
public record Job(UUID id, String type, JobTenant tenant, JobPayload payload, int attempt) {

  public Job {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(tenant, "tenant");
    Objects.requireNonNull(payload, "payload");
    if (attempt < 1) {
      throw new IllegalArgumentException("attempt starts at 1");
    }
  }
}
