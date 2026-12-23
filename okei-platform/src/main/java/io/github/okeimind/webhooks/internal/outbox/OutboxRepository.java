package io.github.okeimind.webhooks.internal.outbox;

import io.github.okeimind.tenancy.TenantScoped;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Linhas de {@code outbox_event}. Roda no contexto de tenant da transação: a RLS só aceita a linha
 * do escopo aberto, e a chave do envelope só aceita o envelope com o mesmo trio de tenant.
 */
public class OutboxRepository implements TenantScoped {

  /** Linha a gravar. O payload já está na forma canônica. */
  record Row(
      UUID eventId,
      UUID organizationId,
      UUID accountId,
      String environment,
      UUID envelopeId,
      long sequence,
      String type,
      String payload,
      Instant createdAt) {}

  private final JdbcTemplate jdbc;

  public OutboxRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  /** Grava a linha, com {@code dispatched_at} nulo. */
  public void insert(Row row) {
    jdbc.update(
        "INSERT INTO public.outbox_event (event_id, organization_id, account_id, environment,"
            + " envelope_id, sequence, type, payload, created_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)",
        row.eventId(),
        row.organizationId(),
        row.accountId(),
        row.environment(),
        row.envelopeId(),
        row.sequence(),
        row.type(),
        row.payload(),
        Timestamp.from(row.createdAt()));
  }
}
