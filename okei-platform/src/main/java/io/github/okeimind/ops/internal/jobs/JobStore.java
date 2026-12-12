package io.github.okeimind.ops.internal.jobs;

import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.JobTenant;
import io.github.okeimind.tenancy.TenantScoped;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Acesso à tabela {@code job}. A reivindicação passa pela função de bootstrap {@code claim_jobs},
 * sem contexto de tenant; todo o resto roda na transação de quem chama, depois de {@link
 * #openAccountContext}.
 *
 * <p>As mudanças de estado exigem o job em execução com o mesmo número de tentativa que o worker
 * reivindicou. Se o lease venceu e outro worker pegou o job, a atualização não acha a linha.
 */
public class JobStore implements TenantScoped {

  private final JdbcTemplate jdbc;

  public JobStore(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  /** Abre o contexto {@code account} do tenant na transação corrente. */
  public void openAccountContext(JobTenant tenant) {
    jdbc.query(
        "SELECT public.open_tenant_context('account', ?, ?, ?)",
        (ResultSet result) -> {},
        tenant.environment(),
        tenant.organizationId(),
        tenant.accountId());
  }

  public void insert(
      UUID id,
      JobTenant tenant,
      String type,
      JobPayload payload,
      int maxAttempts,
      Instant runAt,
      Instant createdAt) {
    jdbc.update(
        """
        INSERT INTO public.job
          (id, organization_id, account_id, environment, type, payload, max_attempts, run_at,
           created_at)
        VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)
        """,
        id,
        tenant.organizationId(),
        tenant.accountId(),
        tenant.environment(),
        type,
        payload.toJson(),
        maxAttempts,
        utc(runAt),
        utc(createdAt));
  }

  /** Reivindica até {@code limit} jobs do tipo, com lease até {@code now + lease}. */
  public List<ClaimedJob> claim(String type, int limit, Instant now, Duration lease) {
    return jdbc.query(
        """
        SELECT job_id, organization_id, account_id, environment, attempt
          FROM public.claim_jobs(?, ?, ?, make_interval(secs => ?))
        """,
        (result, row) ->
            new ClaimedJob(
                result.getObject("job_id", UUID.class),
                type,
                new JobTenant(
                    result.getObject("organization_id", UUID.class),
                    result.getObject("account_id", UUID.class),
                    result.getString("environment")),
                result.getInt("attempt")),
        type,
        limit,
        utc(now),
        lease.toMillis() / 1000.0);
  }

  /** Lê o job no contexto aberto. Vazio se a linha não existe ou não pertence ao contexto. */
  public Optional<StoredJob> find(UUID id) {
    return jdbc
        .query(
            """
            SELECT type, payload::text, status, attempts, max_attempts
              FROM public.job
             WHERE id = ?
            """,
            JobStore::storedJob,
            id)
        .stream()
        .findFirst();
  }

  public boolean complete(UUID id, int attempt, Instant now) {
    return jdbc.update(
            """
            UPDATE public.job
               SET status = 'done', lease_until = NULL, last_error = NULL, finished_at = ?
             WHERE id = ? AND status = 'running' AND attempts = ?
            """,
            utc(now),
            id,
            attempt)
        == 1;
  }

  public boolean reschedule(UUID id, int attempt, Instant runAt, String error) {
    return jdbc.update(
            """
            UPDATE public.job
               SET status = 'pending', lease_until = NULL, run_at = ?, last_error = ?
             WHERE id = ? AND status = 'running' AND attempts = ?
            """,
            utc(runAt),
            error,
            id,
            attempt)
        == 1;
  }

  public boolean fail(UUID id, int attempt, Instant now, String error) {
    return jdbc.update(
            """
            UPDATE public.job
               SET status = 'failed', lease_until = NULL, last_error = ?, finished_at = ?
             WHERE id = ? AND status = 'running' AND attempts = ?
            """,
            error,
            utc(now),
            id,
            attempt)
        == 1;
  }

  private static StoredJob storedJob(ResultSet result, int row) throws SQLException {
    return new StoredJob(
        result.getString("type"),
        JobPayload.fromJson(result.getString("payload")),
        result.getString("status"),
        result.getInt("attempts"),
        result.getInt("max_attempts"));
  }

  private static OffsetDateTime utc(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }

  /** Job reivindicado: id, tenant e o número da tentativa que coube a este worker. */
  public record ClaimedJob(UUID id, String type, JobTenant tenant, int attempt) {}

  /** Linha do job lida no contexto do tenant. */
  public record StoredJob(
      String type, JobPayload payload, String status, int attempts, int maxAttempts) {}
}
