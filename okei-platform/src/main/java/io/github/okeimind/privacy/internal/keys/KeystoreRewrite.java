package io.github.okeimind.privacy.internal.keys;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reescrita diária da {@code signer_key} com {@code VACUUM (FULL, VERBOSE)}, pelo papel {@code
 * ks_maintainer} (só {@code MAINTAIN} na tabela). A reescrita grava a tabela num arquivo novo só
 * com as linhas vivas, e a chave destruída deixa os arquivos da tabela; ela continua no WAL e nos
 * backups até a retenção vencer.
 *
 * <p>As rodadas são de hora em hora, e a reescrita só roda quando a última bem-sucedida, gravada em
 * {@code maintenance_run} no keystore, tem 23 h ou mais: uma por dia, e uma rodada que falha é
 * repetida na hora seguinte. Conta como sucesso só a reescrita que não copiou tupla morta (o aviso
 * "dead row versions cannot be removed yet" do {@code VERBOSE} com valor 0) e que deixou as colunas
 * secretas sem estatística do planejador ({@code secret_column_statistics}).
 *
 * <p>O {@code lock_timeout} é curto: sem a trava exclusiva, a reescrita falha sem deixar as
 * escritas do {@code ks_app} esperando além dele. Toda rodada que não reescreve confere a idade da
 * última reescrita bem-sucedida gravada (ou da subida da instância, se nunca houve uma) e, com 24 h
 * ou mais, emite o alerta {@value #OVERDUE_ALERT}. O alerta de verdade é sobre a métrica {@value
 * #LAST_SUCCESS_METRIC}: agora menos o máximo dela entre as instâncias acima de 24 h.
 */
public final class KeystoreRewrite {

  public static final String DURATION_METRIC = "okei.keystore.rewrite.duration";
  public static final String LAST_SUCCESS_METRIC = "okei.keystore.rewrite.last.success";
  public static final String FAILURES_METRIC = "okei.keystore.rewrite.failures";
  public static final String OVERDUE_METRIC = "okei.keystore.rewrite.overdue";
  public static final String OVERDUE_ALERT = "keystore_rewrite_overdue";
  public static final String STATISTICS_METRIC = "okei.keystore.rewrite.secret.statistics";
  public static final String STATISTICS_ALERT = "keystore_secret_statistics";
  public static final String DEAD_ROWS_METRIC = "okei.keystore.rewrite.dead.rows.kept";
  public static final Duration OVERDUE_AFTER = Duration.ofHours(24);
  public static final Duration MIN_INTERVAL = Duration.ofHours(23);
  public static final Duration DEFAULT_LOCK_TIMEOUT = Duration.ofMillis(500);

  static final String TASK = "signer_key_rewrite";

  private static final Logger LOG = LoggerFactory.getLogger(KeystoreRewrite.class);

  private static final Pattern DEAD_ROWS =
      Pattern.compile("(\\d+) dead row versions cannot be removed yet");

  /** Resultado de uma rodada. */
  public enum Outcome {
    REWRITTEN,
    /** A última reescrita bem-sucedida tem menos de 23 h; nada a fazer. */
    SKIPPED,
    LOCK_TIMEOUT,
    /** A reescrita copiou tupla morta que uma transação aberta ainda enxerga. */
    DEAD_ROWS_KEPT,
    /** Há estatística de coluna secreta: alerta {@value #STATISTICS_ALERT}. */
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
  private final Counter deadRowsKept;
  private final AtomicLong lastSuccessEpochSeconds;
  private final Instant started;

  public KeystoreRewrite(
      DataSource maintainer, Clock clock, MeterRegistry registry, Duration lockTimeout) {
    this.maintainer = maintainer;
    this.clock = clock;
    this.lockTimeout = lockTimeout;
    this.duration = registry.timer(DURATION_METRIC);
    this.failures = registry.counter(FAILURES_METRIC);
    this.overdue = registry.counter(OVERDUE_METRIC);
    this.secretStatistics = registry.counter(STATISTICS_METRIC);
    this.deadRowsKept = registry.counter(DEAD_ROWS_METRIC);
    this.lastSuccessEpochSeconds =
        Objects.requireNonNull(registry.gauge(LAST_SUCCESS_METRIC, new AtomicLong()));
    this.started = clock.instant();
  }

  /** Rodada agendada: reescreve se a última reescrita bem-sucedida tem 23 h ou mais. */
  public Outcome run() {
    return round(false);
  }

  /** Reescreve agora, sem olhar a última reescrita bem-sucedida. */
  public Outcome rewriteNow() {
    return round(true);
  }

  private Outcome round(boolean force) {
    Optional<Instant> last;
    try {
      last = lastSuccess();
    } catch (SQLException e) {
      return failed(Outcome.FAILED, e, Optional.empty());
    }
    last.ifPresent(instant -> lastSuccessEpochSeconds.set(instant.getEpochSecond()));
    if (!force
        && last.isPresent()
        && Duration.between(last.get(), clock.instant()).compareTo(MIN_INTERVAL) < 0) {
      return Outcome.SKIPPED;
    }
    long begin = System.nanoTime();
    long deadRows;
    try (Connection connection = maintainer.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(true);
      statement.execute("SET lock_timeout = '" + lockTimeout.toMillis() + "ms'");
      statement.execute("VACUUM (FULL, VERBOSE) public.signer_key");
      deadRows = deadRowsKept(statement.getWarnings());
      int statistics = secretStatistics(statement);
      if (statistics != 0) {
        secretStatistics.increment();
        LOG.atError()
            .addKeyValue("alert", STATISTICS_ALERT)
            .addKeyValue("count", statistics)
            .log("{}: planner statistics hold secret keystore columns", STATISTICS_ALERT);
        return failed(Outcome.SECRET_STATISTICS, null, last);
      }
      if (deadRows > 0) {
        deadRowsKept.increment(deadRows);
        LOG.atWarn()
            .addKeyValue("dead_rows_kept", deadRows)
            .log("keystore signer_key rewrite kept {} dead row versions", deadRows);
        return failed(Outcome.DEAD_ROWS_KEPT, null, last);
      }
      Instant now = clock.instant();
      recordSuccess(connection, now);
      lastSuccessEpochSeconds.set(now.getEpochSecond());
    } catch (SQLException e) {
      return failed(
          "55P03".equals(e.getSQLState()) ? Outcome.LOCK_TIMEOUT : Outcome.FAILED, e, last);
    }
    long elapsed = System.nanoTime() - begin;
    duration.record(elapsed, TimeUnit.NANOSECONDS);
    LOG.atInfo()
        .addKeyValue("duration_ms", TimeUnit.NANOSECONDS.toMillis(elapsed))
        .log("keystore signer_key rewritten");
    return Outcome.REWRITTEN;
  }

  /**
   * Soma do "N dead row versions cannot be removed yet" nos avisos do {@code VERBOSE}. O número vem
   * no detalhe do aviso, que o driver do PostgreSQL expõe por {@code
   * getServerErrorMessage().getDetail()}; o método é lido por reflexão para o código não depender
   * do driver em tempo de compilação. Sem o detalhe, a mensagem e o texto do aviso também são
   * lidos.
   */
  static long deadRowsKept(@Nullable SQLWarning warnings) {
    long total = 0;
    for (SQLWarning warning = warnings; warning != null; warning = warning.getNextWarning()) {
      String text = detail(warning) + "\n" + warning.getMessage();
      Matcher matcher = DEAD_ROWS.matcher(text);
      while (matcher.find()) {
        total += Long.parseLong(matcher.group(1));
      }
    }
    return total;
  }

  private static String detail(SQLWarning warning) {
    try {
      Object server = warning.getClass().getMethod("getServerErrorMessage").invoke(warning);
      if (server == null) {
        return "";
      }
      Object detail = server.getClass().getMethod("getDetail").invoke(server);
      return detail == null ? "" : detail.toString();
    } catch (ReflectiveOperationException | RuntimeException e) {
      return "";
    }
  }

  private Optional<Instant> lastSuccess() throws SQLException {
    try (Connection connection = maintainer.getConnection();
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT succeeded_at FROM public.maintenance_run WHERE task = ?")) {
      statement.setString(1, TASK);
      try (ResultSet result = statement.executeQuery()) {
        return result.next() ? Optional.of(result.getTimestamp(1).toInstant()) : Optional.empty();
      }
    }
  }

  private static void recordSuccess(Connection connection, Instant now) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO public.maintenance_run (task, succeeded_at) VALUES (?, ?)"
                + " ON CONFLICT (task) DO UPDATE SET succeeded_at = EXCLUDED.succeeded_at")) {
      statement.setString(1, TASK);
      statement.setTimestamp(2, Timestamp.from(now));
      statement.executeUpdate();
    }
  }

  /** Linhas de estatística e alvos diferentes de 0 nas colunas secretas, só a contagem. */
  private static int secretStatistics(Statement statement) throws SQLException {
    try (ResultSet result = statement.executeQuery("SELECT public.secret_column_statistics()")) {
      result.next();
      return result.getInt(1);
    }
  }

  private Outcome failed(Outcome outcome, @Nullable SQLException e, Optional<Instant> last) {
    failures.increment();
    String state = e == null || e.getSQLState() == null ? "none" : e.getSQLState();
    LOG.atWarn()
        .addKeyValue("outcome", outcome.name())
        .addKeyValue("sql_state", state)
        .log("keystore signer_key rewrite failed with SQLSTATE {}", state);
    Instant reference = last.orElse(started);
    if (Duration.between(reference, clock.instant()).compareTo(OVERDUE_AFTER) >= 0) {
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
