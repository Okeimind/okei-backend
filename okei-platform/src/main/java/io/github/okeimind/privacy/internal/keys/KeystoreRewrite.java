package io.github.okeimind.privacy.internal.keys;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reescrita diária da {@code signer_key} com {@code VACUUM FULL}, pelo papel {@code ks_maintainer}
 * (só {@code MAINTAIN} na tabela). A reescrita grava a tabela num arquivo novo só com as linhas
 * vivas, e a chave destruída deixa os arquivos do banco; ela continua no WAL arquivado e nos
 * backups até a retenção vencer.
 *
 * <p>O {@code lock_timeout} é curto: sem a trava exclusiva, a reescrita falha sem deixar as
 * escritas do {@code ks_app} esperando além dele, e a rodada seguinte tenta de novo. Uma rodada que
 * falha 24 h ou mais depois da última reescrita bem-sucedida (ou da subida da instância) emite o
 * alerta {@value #OVERDUE_ALERT}.
 *
 * <p>Depois do {@code VACUUM FULL}, a rodada confere pela função {@code secret_column_statistics}
 * que nenhuma coluna secreta tem estatística do planejador nem alvo de estatística diferente de 0;
 * se tiver, a rodada falha com o alerta {@value #STATISTICS_ALERT}.
 *
 * <p>Métricas: {@value #DURATION_METRIC} (duração das reescritas bem-sucedidas; acima de 5 s, o
 * método muda), {@value #LAST_SUCCESS_METRIC} (instante da última, em segundos desde a época),
 * {@value #FAILURES_METRIC} e {@value #OVERDUE_METRIC}.
 */
public final class KeystoreRewrite {

  public static final String DURATION_METRIC = "okei.keystore.rewrite.duration";
  public static final String LAST_SUCCESS_METRIC = "okei.keystore.rewrite.last.success";
  public static final String FAILURES_METRIC = "okei.keystore.rewrite.failures";
  public static final String OVERDUE_METRIC = "okei.keystore.rewrite.overdue";
  public static final String OVERDUE_ALERT = "keystore_rewrite_overdue";
  public static final String STATISTICS_METRIC = "okei.keystore.rewrite.secret.statistics";
  public static final String STATISTICS_ALERT = "keystore_secret_statistics";
  public static final Duration OVERDUE_AFTER = Duration.ofHours(24);
  public static final Duration DEFAULT_LOCK_TIMEOUT = Duration.ofSeconds(2);

  private static final Logger LOG = LoggerFactory.getLogger(KeystoreRewrite.class);

  /** Resultado de uma rodada. */
  public enum Outcome {
    REWRITTEN,
    LOCK_TIMEOUT,
    /**
     * A reescrita rodou, mas há estatística de coluna secreta: alerta {@value #STATISTICS_ALERT}.
     */
    SECRET_STATISTICS,
    FAILED
  }

  private final DataSource maintainer;
  private final Clock clock;
  private final Duration lockTimeout;
  private final Timer duration;
  private final Counter failures;
  private final Counter overdue;
  private final Counter secretStatistics;
  private final AtomicLong lastSuccessEpochSeconds;
  private volatile Instant lastSuccessOrStart;

  public KeystoreRewrite(
      DataSource maintainer, Clock clock, MeterRegistry registry, Duration lockTimeout) {
    this.maintainer = maintainer;
    this.clock = clock;
    this.lockTimeout = lockTimeout;
    this.duration = registry.timer(DURATION_METRIC);
    this.failures = registry.counter(FAILURES_METRIC);
    this.overdue = registry.counter(OVERDUE_METRIC);
    this.secretStatistics = registry.counter(STATISTICS_METRIC);
    this.lastSuccessEpochSeconds =
        Objects.requireNonNull(registry.gauge(LAST_SUCCESS_METRIC, new AtomicLong()));
    this.lastSuccessOrStart = clock.instant();
  }

  /** Uma rodada da reescrita. Nunca lança: o resultado e as métricas dizem o que aconteceu. */
  public Outcome run() {
    long started = System.nanoTime();
    try (Connection connection = maintainer.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(true);
      statement.execute("SET lock_timeout = '" + lockTimeout.toMillis() + "ms'");
      statement.execute("VACUUM (FULL) public.signer_key");
      int statistics = secretStatistics(statement);
      if (statistics != 0) {
        secretStatistics.increment();
        LOG.atError()
            .addKeyValue("alert", STATISTICS_ALERT)
            .addKeyValue("count", statistics)
            .log("{}: planner statistics hold secret keystore columns", STATISTICS_ALERT);
        return failed(Outcome.SECRET_STATISTICS, null);
      }
    } catch (SQLException e) {
      return failed("55P03".equals(e.getSQLState()) ? Outcome.LOCK_TIMEOUT : Outcome.FAILED, e);
    }
    long elapsed = System.nanoTime() - started;
    duration.record(elapsed, TimeUnit.NANOSECONDS);
    Instant now = clock.instant();
    lastSuccessOrStart = now;
    lastSuccessEpochSeconds.set(now.getEpochSecond());
    LOG.atInfo()
        .addKeyValue("duration_ms", TimeUnit.NANOSECONDS.toMillis(elapsed))
        .log("keystore signer_key rewritten");
    return Outcome.REWRITTEN;
  }

  /** Linhas de estatística e alvos diferentes de 0 nas colunas secretas, só a contagem. */
  private static int secretStatistics(Statement statement) throws SQLException {
    try (ResultSet result = statement.executeQuery("SELECT public.secret_column_statistics()")) {
      result.next();
      return result.getInt(1);
    }
  }

  private Outcome failed(Outcome outcome, @Nullable SQLException e) {
    failures.increment();
    String state = e == null || e.getSQLState() == null ? "none" : e.getSQLState();
    LOG.atWarn()
        .addKeyValue("outcome", outcome.name())
        .addKeyValue("sql_state", state)
        .log("keystore signer_key rewrite failed with SQLSTATE {}", state);
    if (Duration.between(lastSuccessOrStart, clock.instant()).compareTo(OVERDUE_AFTER) >= 0) {
      overdue.increment();
      LOG.atError()
          .addKeyValue("alert", OVERDUE_ALERT)
          .log("{}: no successful rewrite of signer_key in 24 h", OVERDUE_ALERT);
    }
    return outcome;
  }

  @Override
  public String toString() {
    return "KeystoreRewrite";
  }
}
