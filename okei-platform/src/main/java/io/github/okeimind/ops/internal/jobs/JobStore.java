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
 * <p>As mudanças de estado passam pelas funções {@code complete_job}, {@code reschedule_job},
 * {@code fail_job} e {@code release_job}, que exigem o job em execução e o token de lease da
 * reivindicação. Cada reivindicação grava outro token; se o lease venceu e outro worker pegou o
 * job, a função não muda a linha e devolve {@code false}. O token não vai para log, erro nem
 * mensagem de exceção.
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
        SELECT job_id, organization_id, account_id, environment, attempt, lease_token
          FROM public.claim_jobs(?, ?, make_interval(secs => ?))
        """,
        (result, row) ->
            new ClaimedJob(
                result.getObject("job_id", UUID.class),
                type,
                result.getObject("organization_id", UUID.class),
                result.getObject("account_id", UUID.class),
                result.getString("environment"),
                result.getInt("attempt"),
                result.getObject("lease_token", UUID.class)),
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

  /** Conclui o job reivindicado. Devolve {@code false} se o job já não pertence a este worker. */
  public boolean complete(ClaimedJob job, Instant now) {
    return transition("SELECT public.complete_job(?, ?, ?)", job.id(), job.leaseToken(), utc(now));
  }

  /** Devolve o job à fila, para rodar depois de {@code delay} pelo relógio do banco. */
  public boolean reschedule(ClaimedJob job, Duration delay, String error) {
    return transition(
        "SELECT public.reschedule_job(?, ?, make_interval(secs => ?), ?)",
        job.id(),
        job.leaseToken(),
        seconds(delay),
        error);
  }

  /** Encerra o job como falha definitiva. */
  public boolean fail(ClaimedJob job, Instant now, String error) {
    return transition(
        "SELECT public.fail_job(?, ?, ?, ?)", job.id(), job.leaseToken(), utc(now), error);
  }

  /**
   * Devolve à fila, sem gastar a tentativa, o job reivindicado que não começou. Quem chama garante
   * que o tratador não foi chamado. Devolve {@code false} se o job já não pertence a este worker.
   */
  public boolean release(ClaimedJob job) {
    return transition("SELECT public.release_job(?, ?)", job.id(), job.leaseToken());
  }

  private boolean transition(String sql, Object... arguments) {
    return Boolean.TRUE.equals(jdbc.queryForObject(sql, Boolean.class, arguments));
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
   * Job reivindicado: id, tenant como está na linha, o número da tentativa que coube a este worker
   * e o token de lease da reivindicação. O {@link #toString()} deixa de fora o token e o tenant.
   */
  public record ClaimedJob(
      UUID id,
      String type,
      UUID organizationId,
      UUID accountId,
      String environment,
      int attempt,
      UUID leaseToken) {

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

    @Override
    public String toString() {
      return "ClaimedJob[id=" + id + ", type=" + type + ", attempt=" + attempt + "]";
    }
  }

  /** Linha do job lida no contexto do tenant. */
  public record StoredJob(
      String type, JobPayload payload, String status, int attempts, int maxAttempts) {}
}
