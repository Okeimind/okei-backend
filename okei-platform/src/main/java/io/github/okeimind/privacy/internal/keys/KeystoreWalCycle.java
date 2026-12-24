package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.shared.ClockAnomaly;
import io.github.okeimind.shared.LastSuccessGauge;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Ciclo de WAL do keystore, depois do fim da rodada diária da reescrita, pelo papel {@code
 * ks_maintainer}. A reescrita tira a chave destruída da tabela, mas o segmento de WAL que a guarda
 * é reciclado com os bytes dentro, renomeado para um nome futuro, até o WAL chegar de novo a ele. O
 * ciclo dá essa volta: cada passo é um batimento ({@code UPDATE} de {@code beat} na linha {@code
 * wal_cycle} da {@code maintenance_run}, numa transação própria), {@code pg_switch_wal()} e {@code
 * CHECKPOINT}. A troca preenche com zeros o resto do segmento; sem WAL novo desde a troca anterior
 * ela não muda de segmento, e é por isso que o batimento vem antes de cada troca.
 *
 * <p>O ciclo conclui com duas condições: (1) K trocas efetivas, com K = ⌈({@code max_wal_size} +
 * {@code wal_keep_size}) / {@code wal_segment_size}⌉ + 2, valores lidos do servidor a cada ciclo
 * por {@code pg_show_all_settings()}, a função de leitura das configurações; (2) depois de uma
 * troca, {@code pg_ls_waldir()} sem nenhum arquivo com nome até o segmento do começo do ciclo (que
 * não é anterior ao do fim da rodada), e o segmento atual depois do maior nome listado naquela vez.
 * Um slot ou o {@code wal_keep_size} que segura um segmento antigo impede a condição (2): o ciclo
 * fica pendente e volta no intervalo da nova tentativa.
 *
 * <p>O estado fica no keystore e sobrevive à queda do {@code worker}: {@code pending_since} é o fim
 * da rodada que pediu o ciclo, gravado na transação do sucesso da última partição pendente, e só
 * volta a nulo na conclusão, que grava {@code succeeded_at}. O alerta {@value #OVERDUE_ALERT} sai
 * quando {@code pending_since} tem 24 h ou mais. {@value #LAST_SUCCESS_METRIC} sai de {@code
 * succeeded_at} e não existe antes do primeiro ciclo concluído. As métricas não têm rótulo, e
 * nenhum log, exceção ou métrica traz LSN, nome de segmento nem nome de arquivo do {@code pg_wal}.
 */
public final class KeystoreWalCycle {

  public static final String TASK = "wal_cycle";
  public static final String SWITCHES_METRIC = "okei.keystore.wal.cycle.switches";
  public static final String RING_METRIC = "okei.keystore.wal.cycle.ring";
  public static final String LAST_SUCCESS_METRIC = "okei.keystore.wal.cycle.last.success";
  public static final String OVERDUE_FLAG_METRIC = "okei.keystore.wal.cycle.overdue.flag";
  public static final String OVERDUE_METRIC = "okei.keystore.wal.cycle.overdue";
  public static final String FAILURES_METRIC = "okei.keystore.wal.cycle.failures";
  public static final String OVERDUE_ALERT = "keystore_wal_cycle_overdue";
  public static final Duration OVERDUE_AFTER = Duration.ofHours(24);

  /** Trocas além do anel, pela fórmula de K. */
  static final int EXTRA_SWITCHES = 2;

  /** Trocas seguidas sem mudar de segmento antes de o ciclo desistir. */
  static final int IDLE_SWITCHES = 3;

  private static final Logger LOG = LoggerFactory.getLogger(KeystoreWalCycle.class);

  private static final Pattern SEGMENT = Pattern.compile("[0-9A-F]{24}");
  private static final Pattern UNIT = Pattern.compile("(\\d*)\\s*([A-Za-z]*)");

  /** Resultado de uma execução. */
  public enum Outcome {
    /** Nenhum ciclo pendente. */
    NOT_PENDING,
    /** Pendente, mas a última tentativa desta instância falhou há menos que o intervalo. */
    WAITING_RETRY,
    COMPLETED,
    /** Um arquivo até o segmento do começo do ciclo continua no {@code pg_wal}. */
    RETAINED,
    /** O {@code pg_switch_wal()} parou de mudar de segmento. */
    NO_SWITCH,
    /** As trocas passaram do teto sem o segmento atual passar do maior nome listado. */
    RING_NOT_PASSED,
    /** Erro do servidor no meio do ciclo, ou estado ilegível. */
    FAILED
  }

  /**
   * Resultado de uma execução: o desfecho, as trocas efetivas, o K lido (0 se o ciclo não rodou), o
   * pedido pendente depois da execução e se ele está em atraso.
   */
  public record Result(
      Outcome outcome, long switches, long ring, Optional<Instant> pendingSince, boolean overdue) {}

  private final DataSource maintainer;
  private final Clock clock;
  private final MeterRegistry registry;
  private final Duration lockTimeout;
  private final Duration retryInterval;
  private final Counter switchesCounter;
  private final AtomicLong ringGauge = new AtomicLong();
  private final LastSuccessGauge lastSuccessGauge;
  private final ClockAnomaly clockAnomaly;
  private final AtomicLong overdueGauge = new AtomicLong();
  private volatile @Nullable Instant lastFailure;
  private volatile Optional<Instant> lastKnownPending = Optional.empty();

  public KeystoreWalCycle(
      DataSource maintainer,
      Clock clock,
      MeterRegistry registry,
      Duration lockTimeout,
      Duration retryInterval) {
    this.maintainer = maintainer;
    this.clock = clock;
    this.registry = registry;
    this.lockTimeout = lockTimeout;
    this.retryInterval = retryInterval;
    this.switchesCounter = registry.counter(SWITCHES_METRIC);
    gauge(RING_METRIC, ringGauge);
    this.lastSuccessGauge =
        new LastSuccessGauge(
            registry,
            clock,
            LAST_SUCCESS_METRIC,
            "Instante do último ciclo de WAL do keystore concluído, em segundos desde a época",
            Tags.empty());
    this.clockAnomaly = new ClockAnomaly(registry, "keystore_wal_cycle");
    gauge(OVERDUE_FLAG_METRIC, overdueGauge);
  }

  /** Publica o instante do último ciclo concluído, lido do keystore, sem fazer ciclo nenhum. */
  void publishLastSuccess() throws SQLException {
    publish(state());
  }

  /** Publica o último ciclo concluído. Um instante no futuro além da tolerância é anomalia. */
  private void publish(State state) {
    Instant now = clock.instant();
    Instant failure = lastFailure;
    if (state.succeededAt().filter(at -> ClockAnomaly.ahead(at, now)).isPresent()
        || (state.pendingSince() != null
            && ClockAnomaly.ahead(state.pendingSince().toInstant(), now))
        || (failure != null && ClockAnomaly.ahead(failure, now))) {
      clockAnomaly.record();
    }
    state.succeededAt().ifPresent(lastSuccessGauge::restored);
  }

  /**
   * Faz o ciclo se há pedido pendente e confere o atraso. Um instante no futuro além da tolerância
   * conta como prazo vencido, na espera da nova tentativa e no atraso.
   */
  public Result run() {
    State state;
    try {
      state = state();
    } catch (SQLException e) {
      LOG.atWarn()
          .addKeyValue("sql_state", sqlState(e))
          .log("keystore WAL cycle state could not be read: SQLSTATE {}", sqlState(e));
      return finish(Outcome.FAILED, 0, 0, lastKnownPending);
    }
    publish(state);
    if (state.pendingSince() == null) {
      lastFailure = null;
      return finish(Outcome.NOT_PENDING, 0, 0, Optional.empty());
    }
    Instant pending = state.pendingSince().toInstant();
    Instant failure = lastFailure;
    if (failure != null && !ClockAnomaly.elapsed(failure, clock.instant(), retryInterval)) {
      return finish(Outcome.WAITING_RETRY, 0, 0, Optional.of(pending));
    }
    Attempt attempt = cycle(state.pendingSince());
    if (attempt.outcome() == Outcome.COMPLETED) {
      lastFailure = null;
      lastSuccessGauge.concluded(attempt.completedAt());
      LOG.atInfo()
          .addKeyValue("switches", attempt.switches())
          .addKeyValue("ring", attempt.ring())
          .log("keystore WAL cycle completed with {} switches", attempt.switches());
      return finish(Outcome.COMPLETED, attempt.switches(), attempt.ring(), Optional.empty());
    }
    lastFailure = clock.instant();
    registry.counter(FAILURES_METRIC).increment();
    LOG.atWarn()
        .addKeyValue("outcome", attempt.outcome().name())
        .addKeyValue("sql_state", attempt.sqlState())
        .addKeyValue("switches", attempt.switches())
        .log(
            "keystore WAL cycle did not finish: {} after {} switches, SQLSTATE {}",
            attempt.outcome().name(),
            attempt.switches(),
            attempt.sqlState());
    return finish(attempt.outcome(), attempt.switches(), attempt.ring(), Optional.of(pending));
  }

  /** Atualiza o atraso e o último pedido conhecido, e devolve o resultado. */
  private Result finish(Outcome outcome, long switches, long ring, Optional<Instant> pending) {
    lastKnownPending = pending;
    boolean overdue =
        pending.isPresent() && ClockAnomaly.elapsed(pending.get(), clock.instant(), OVERDUE_AFTER);
    overdueGauge.set(overdue ? 1 : 0);
    if (overdue) {
      registry.counter(OVERDUE_METRIC).increment();
      LOG.atError()
          .addKeyValue("alert", OVERDUE_ALERT)
          .log("{}: keystore WAL cycle pending for 24 h or more", OVERDUE_ALERT);
    }
    return new Result(outcome, switches, ring, pending, overdue);
  }

  private record State(@Nullable Timestamp pendingSince, Optional<Instant> succeededAt) {}

  private record Attempt(
      Outcome outcome, long switches, long ring, String sqlState, Instant completedAt) {}

  private State state() throws SQLException {
    try (Connection connection = KeystoreSessions.open(maintainer, lockTimeout);
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT pending_since, succeeded_at FROM public.maintenance_run WHERE task = ?")) {
      statement.setString(1, TASK);
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next()) {
          throw new SQLException("keystore WAL cycle state row is missing", "02000");
        }
        Timestamp succeeded = result.getTimestamp(2);
        return new State(
            result.getTimestamp(1),
            succeeded == null ? Optional.empty() : Optional.of(succeeded.toInstant()));
      }
    }
  }

  /** Uma tentativa do ciclo numa conexão própria, em autocommit. */
  private Attempt cycle(Timestamp pendingSince) {
    long switches = 0;
    long ring = 0;
    try (Connection connection = KeystoreSessions.open(maintainer, lockTimeout)) {
      connection.setAutoCommit(true);
      ring = ring(connection);
      ringGauge.set(ring);
      String boundary = segment(connection);
      String horizon = null;
      long ceiling = ring * 3;
      int idle = 0;
      while (switches < ceiling) {
        beat(connection);
        String before = segment(connection);
        switchWal(connection);
        checkpoint(connection);
        String after = segment(connection);
        if (after.compareTo(before) <= 0) {
          if (++idle >= IDLE_SWITCHES) {
            return new Attempt(Outcome.NO_SWITCH, switches, ring, "none", Instant.EPOCH);
          }
          continue;
        }
        idle = 0;
        switches++;
        switchesCounter.increment();
        List<String> files = walFiles(connection);
        boolean retained = files.stream().anyMatch(file -> file.compareTo(boundary) <= 0);
        if (retained) {
          if (switches >= ring) {
            return new Attempt(Outcome.RETAINED, switches, ring, "none", Instant.EPOCH);
          }
          continue;
        }
        if (horizon == null) {
          horizon = files.stream().max(String::compareTo).orElse(after);
        }
        if (switches >= ring && after.compareTo(horizon) > 0) {
          Instant at = clock.instant();
          complete(connection, pendingSince, at);
          return new Attempt(Outcome.COMPLETED, switches, ring, "none", at);
        }
      }
      return new Attempt(Outcome.RING_NOT_PASSED, switches, ring, "none", Instant.EPOCH);
    } catch (SQLException e) {
      return new Attempt(Outcome.FAILED, switches, ring, sqlState(e), Instant.EPOCH);
    }
  }

  /**
   * K = ⌈({@code max_wal_size} + {@code wal_keep_size}) / {@code wal_segment_size}⌉ + 2, com os
   * valores que o servidor usa agora, lidos por {@code pg_show_all_settings()}, sem gravar nada.
   */
  static long ring(Connection connection) throws SQLException {
    long maxWal = -1;
    long keep = -1;
    long segment = -1;
    try (Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT name, setting, unit FROM pg_catalog.pg_show_all_settings()"
                    + " WHERE name IN ('max_wal_size', 'wal_keep_size', 'wal_segment_size')")) {
      while (result.next()) {
        long bytes = bytes(result.getString(2), result.getString(3));
        switch (result.getString(1)) {
          case "max_wal_size" -> maxWal = bytes;
          case "wal_keep_size" -> keep = bytes;
          case "wal_segment_size" -> segment = bytes;
          default -> {}
        }
      }
    }
    if (maxWal < 0 || keep < 0 || segment <= 0) {
      throw new SQLException("keystore WAL settings are not readable", "22023");
    }
    return Math.ceilDiv(maxWal + keep, segment) + EXTRA_SWITCHES;
  }

  /** Valor da configuração em bytes, pela unidade da linha ({@code B}, {@code 8kB}, ...). */
  static long bytes(String setting, @Nullable String unit) throws SQLException {
    long value;
    try {
      value = Long.parseLong(setting.trim());
    } catch (NumberFormatException e) {
      throw new SQLException("keystore WAL setting is not a number", "22023");
    }
    if (unit == null || unit.isBlank()) {
      return value;
    }
    Matcher matcher = UNIT.matcher(unit.trim());
    if (!matcher.matches()) {
      throw new SQLException("keystore WAL setting has an unknown unit", "22023");
    }
    long multiple = matcher.group(1).isEmpty() ? 1 : Long.parseLong(matcher.group(1));
    long scale =
        switch (matcher.group(2).toLowerCase(Locale.ROOT)) {
          case "b" -> 1L;
          case "kb" -> 1L << 10;
          case "mb" -> 1L << 20;
          case "gb" -> 1L << 30;
          case "tb" -> 1L << 40;
          default -> throw new SQLException("keystore WAL setting has an unknown unit", "22023");
        };
    return Math.multiplyExact(value, Math.multiplyExact(multiple, scale));
  }

  private static void beat(Connection connection) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "UPDATE public.maintenance_run SET beat = beat + 1 WHERE task = ?")) {
      statement.setString(1, TASK);
      if (statement.executeUpdate() != 1) {
        throw new SQLException("keystore WAL cycle state row is missing", "02000");
      }
    }
  }

  private static void switchWal(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.executeQuery("SELECT pg_catalog.pg_switch_wal()").close();
    }
  }

  private static void checkpoint(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute("CHECKPOINT");
    }
  }

  /** Segmento da posição de inserção atual. */
  private static String segment(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT pg_catalog.pg_walfile_name(pg_catalog.pg_current_wal_insert_lsn())")) {
      result.next();
      return result.getString(1);
    }
  }

  /** Nomes dos segmentos no {@code pg_wal}, sem os outros arquivos. */
  private static List<String> walFiles(Connection connection) throws SQLException {
    List<String> files = new ArrayList<>();
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT name FROM pg_catalog.pg_ls_waldir()")) {
      while (result.next()) {
        String name = result.getString(1);
        if (SEGMENT.matcher(name).matches()) {
          files.add(name);
        }
      }
    }
    return files;
  }

  /** Conclusão numa transação própria: só o pedido que este ciclo atendeu sai. */
  private static void complete(Connection connection, Timestamp pendingSince, Instant at)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "UPDATE public.maintenance_run SET succeeded_at = ?, pending_since = NULL"
                + " WHERE task = ? AND pending_since = ?")) {
      statement.setTimestamp(1, Timestamp.from(at));
      statement.setString(2, TASK);
      statement.setTimestamp(3, pendingSince);
      statement.executeUpdate();
    }
  }

  private static String sqlState(SQLException e) {
    return e.getSQLState() == null ? "none" : e.getSQLState();
  }

  private void gauge(String name, AtomicLong value) {
    Gauge.builder(name, value, AtomicLong::get).strongReference(true).register(registry);
  }

  @Override
  public String toString() {
    return "KeystoreWalCycle";
  }
}
