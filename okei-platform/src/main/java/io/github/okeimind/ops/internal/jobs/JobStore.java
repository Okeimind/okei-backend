package io.github.okeimind.ops.internal.jobs;

import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.JobTenant;
import io.github.okeimind.tenancy.TenantScope;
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
 * sem contexto de tenant; todo o resto roda na transação que o {@code TenantContext} abriu com o
 * escopo {@code account} do job.
 *
 * <p>{@code run_at} e {@code lease_until} são gravados com o {@code clock_timestamp()} do banco, o
 * mesmo relógio que a {@code claim_jobs} usa para decidir quais jobs estão livres. Os instantes que
 * só registram, {@code created_at} e {@code finished_at}, vêm do {@code Clock} da aplicação.
 *
 * <p>As mudanças de estado exigem o job em execução com o mesmo número de tentativa que o worker
 * reivindicou. Se o lease venceu e outro worker pegou o job, a atualização não acha a linha.
 */
public class JobStore implements TenantScoped {

  private final JdbcTemplate jdbc;

  public JobStore(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  public void insert(
      UUID id,
      JobTenant tenant,
      String type,
      JobPayload payload,
      int maxAttempts,
      Instant createdAt) {
    jdbc.update(
        """
        INSERT INTO public.job
          (id, organization_id, account_id, environment, type, payload, max_attempts, run_at,
           created_at)
        VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, clock_timestamp(), ?)
        """,
        id,
        tenant.organizationId(),
        tenant.accountId(),
        tenant.environment(),
        type,
        payload.toJson(),
        maxAttempts,
        utc(createdAt));
  }

  /**
   * Reivindica até {@code limit} jobs do tipo, com lease de {@code lease} pelo relógio do banco.
   * Roda sem contexto de tenant. O tenant de cada job vem como está na linha; quem executa o job o
   * confere ao montar o escopo.
   */
  @TenantScoped.Bootstrap
  public List<ClaimedJob> claim(String type, int limit, Duration lease) {
    return jdbc.query(
        """
        SELECT job_id, organization_id, account_id, environment, attempt
          FROM public.claim_jobs(?, ?, make_interval(secs => ?))
        """,
        (result, row) ->
            new ClaimedJob(
                result.getObject("job_id", UUID.class),
                type,
                result.getObject("organization_id", UUID.class),
                result.getObject("account_id", UUID.class),
                result.getString("environment"),
                result.getInt("attempt")),
        type,
        limit,
        seconds(lease));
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

  /** Devolve o job à fila, para rodar depois de {@code delay} pelo relógio do banco. */
  public boolean reschedule(UUID id, int attempt, Duration delay, String error) {
    return jdbc.update(
            """
            UPDATE public.job
               SET status = 'pending', lease_until = NULL,
                   run_at = clock_timestamp() + make_interval(secs => ?), last_error = ?
             WHERE id = ? AND status = 'running' AND attempts = ?
            """,
            seconds(delay),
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

  private static double seconds(Duration duration) {
    return duration.toMillis() / 1000.0;
  }

  private static OffsetDateTime utc(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }

  /**
   * Job reivindicado: id, tenant como está na linha e o número da tentativa que coube a este
   * worker.
   */
  public record ClaimedJob(
      UUID id, String type, UUID organizationId, UUID accountId, String environment, int attempt) {

    /**
     * Escopo {@code account} do job. Falha com {@code TenantContextException} quando o tenant da
     * linha não fecha.
     */
    public TenantScope scope() {
      return TenantScope.account(environment, organizationId, accountId);
    }

    /** Tenant do job, para o tratador. Só depois de o escopo abrir. */
    public JobTenant tenant() {
      return new JobTenant(organizationId, accountId, environment);
    }
  }

  /** Linha do job lida no contexto do tenant. */
  public record StoredJob(
      String type, JobPayload payload, String status, int attempts, int maxAttempts) {}
}
