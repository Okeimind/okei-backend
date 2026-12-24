package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.internal.keys.KeystorePartitionVerifier.Finding;
import io.github.okeimind.privacy.internal.keys.SignerKeyRewriteRepository.State;
import io.github.okeimind.shared.ClockAnomaly;
import io.github.okeimind.shared.LastSuccessGauge;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reescrita diária da {@code signer_key}, uma partição por vez, com {@code VACUUM (FULL, VERBOSE)}
 * em cada partição pelo nome, pelo papel {@code ks_maintainer} (só {@code MAINTAIN} nas partições).
 * A reescrita grava a partição num arquivo novo só com as linhas vivas, e a chave destruída deixa
 * os arquivos dela; ela continua no WAL e nos backups até a retenção vencer. Durante a cópia, só a
 * partição reescrita fica presa; as leituras das outras 15 seguem.
 *
 * <p>A lista de partições vem do catálogo ({@code pg_inherits}), em ordem de resto, e não de
 * constante: a partição criada à mão também é reescrita. A rodada começa pela verificação das
 * partições ({@link KeystorePartitionVerifier}). O estado de cada partição fica na tabela {@code
 * signer_key_rewrite} do keystore, gravado numa transação própria logo depois da reescrita dela, e
 * sobrevive à queda do {@code worker}: a rodada seguinte reescreve só as que faltam.
 *
 * <p>Uma partição é reescrita quando a última reescrita bem-sucedida dela tem 23 h ou mais (ou
 * nunca houve). A que falha é tentada de novo depois do intervalo de nova tentativa, no mesmo dia.
 * Conta como sucesso só a reescrita que trocou o arquivo da partição, não copiou tupla morta (o
 * aviso "dead row versions cannot be removed yet" do {@code VERBOSE} com valor 0) e deixou as
 * colunas secretas sem estatística do planejador ({@code secret_column_statistics}). Uma que não
 * conta não reinicia o relógio das 24 h da partição.
 *
 * <p>O {@code lock_timeout} é curto: sem a trava exclusiva da partição, a reescrita dela falha sem
 * deixar as leituras e escritas do {@code ks_app} esperando além dele. Toda rodada confere, por
 * partição, a idade da última reescrita bem-sucedida (ou da subida da instância, se nunca houve) e,
 * com 24 h ou mais, emite o alerta {@value #OVERDUE_ALERT} com o rótulo da partição. Os rótulos das
 * métricas são só {@code partition}, com o resto (0 a 15) ou {@code other}.
 *
 * <p>{@value #ROUND_LAST_SUCCESS_METRIC}, sem rótulo, é o instante em que a rodada do dia terminou:
 * o da reescrita da última partição que faltava, pela mesma regra que pede o ciclo de WAL (nenhum
 * resto sem reescrita bem-sucedida nas últimas 23 h). Com uma partição falhando, ele não avança.
 * Sem reescrita conhecida, nem ele nem o de cada partição existem.
 *
 * <p>Depois das partições, a rodada faz o ciclo de WAL ({@link KeystoreWalCycle}) quando a
 * transação do sucesso da última partição pendente do dia o pediu, ou quando um ciclo anterior
 * ficou pendente; ela também confere o atraso dele.
 */
public final class KeystoreRewrite {

  public static final String DURATION_METRIC = "okei.keystore.rewrite.duration";
  public static final String LAST_SUCCESS_METRIC = "okei.keystore.rewrite.last.success";
  public static final String ROUND_LAST_SUCCESS_METRIC = "okei.keystore.rewrite.round.last.success";
  public static final String FAILURES_METRIC = "okei.keystore.rewrite.failures";
  public static final String OVERDUE_METRIC = "okei.keystore.rewrite.overdue";
  public static final String OVERDUE_FLAG_METRIC = "okei.keystore.rewrite.overdue.flag";
  public static final String OVERDUE_ALERT = "keystore_rewrite_overdue";
  public static final String SLOW_METRIC = "okei.keystore.rewrite.slow";
  public static final String SLOW_ALERT = "keystore_rewrite_slow";
  public static final String STATISTICS_METRIC = "okei.keystore.rewrite.secret.statistics";
  public static final String STATISTICS_ALERT = "keystore_secret_statistics";
  public static final String DEAD_ROWS_METRIC = "okei.keystore.rewrite.dead.rows.kept";
  public static final String INCOMPLETE_METRIC = "okei.keystore.rewrite.incomplete";
  public static final String PARTITION_TAG = "partition";
  public static final Duration OVERDUE_AFTER = Duration.ofHours(24);
  public static final Duration MIN_INTERVAL = Duration.ofHours(23);
  public static final Duration DEFAULT_LOCK_TIMEOUT = Duration.ofMillis(500);
  public static final Duration DEFAULT_RETRY_INTERVAL = Duration.ofMinutes(15);

  /** Teto da trava exclusiva de uma partição: acima dele, alerta {@value #SLOW_ALERT}. */
  public static final Duration DURATION_CEILING = Duration.ofSeconds(5);

  private static final Logger LOG = LoggerFactory.getLogger(KeystoreRewrite.class);

  private static final Pattern DEAD_ROWS =
      Pattern.compile("(\\d+) dead row versions cannot be removed yet");

  /** Resultado da reescrita de uma partição numa rodada. */
  public enum Outcome {
    REWRITTEN(null),
    /** A última reescrita bem-sucedida tem menos de 23 h, ou a nova tentativa ainda não venceu. */
    SKIPPED(null),
    LOCK_TIMEOUT("lock_timeout"),
    /** A reescrita copiou tupla morta que uma transação aberta ainda enxerga. */
    DEAD_ROWS_KEPT("dead_rows_kept"),
    /** Há estatística de coluna secreta: alerta {@value #STATISTICS_ALERT}. */
    SECRET_STATISTICS("secret_statistics"),
    /** O arquivo da partição não mudou, por exemplo sem {@code MAINTAIN} nela. */
    NOT_REWRITTEN("not_rewritten"),
    FAILED("failed");

    private final @Nullable String errorCode;

    Outcome(@Nullable String errorCode) {
      this.errorCode = errorCode;
    }

    /** Código fixo gravado em {@code last_error_code}; nulo para os que não são falha. */
    public @Nullable String errorCode() {
      return errorCode;
    }

    public boolean failure() {
      return errorCode != null;
    }
  }

  /** Resultado de uma partição. */
  public record PartitionResult(SignerKeyPartition partition, Outcome outcome) {}

  /**
   * Resultado de uma rodada: o de cada partição listada no catálogo, se a verificação de partições
   * concluiu, os desvios dela e os rótulos das partições em atraso.
   */
  public record Round(
      List<PartitionResult> partitions,
      boolean verified,
      List<Finding> findings,
      Set<String> overdue,
      Optional<KeystoreWalCycle.Result> walCycle) {

    /** Resultado da partição da migração com esse resto, se o catálogo a listou. */
    public Optional<Outcome> outcome(int remainder) {
      return partitions.stream()
          .filter(result ->
              result.partition().expected() && result.partition().remainder() == remainder)
          .map(PartitionResult::outcome)
          .findFirst();
    }

    /** Partições reescritas nesta rodada, pelo nome. */
    public List<String> rewritten() {
      return partitions.stream()
          .filter(result -> result.outcome() == Outcome.REWRITTEN)
          .map(result -> result.partition().table())
          .toList();
    }

    /** Toda partição listada foi reescrita. */
    public boolean allRewritten() {
      return !partitions.isEmpty()
          && partitions.stream().allMatch(result -> result.outcome() == Outcome.REWRITTEN);
    }
  }

  private final DataSource maintainer;
  private final Clock clock;
  private final MeterRegistry registry;
  private final Duration lockTimeout;
  private final Duration retryInterval;
  private final Duration durationCeiling;
  private final SignerKeyRewriteRepository states;
  private final KeystorePartitionVerifier verifier;
  private final @Nullable KeystoreWalCycle walCycle;
  private final Instant started;
  private final LastSuccessGauge roundLastSuccess;
  private final ClockAnomaly clockAnomaly;
  private final Map<String, LastSuccessGauge> lastSuccessGauges = new ConcurrentHashMap<>();
  private final Map<String, AtomicLong> overdueGauges = new ConcurrentHashMap<>();
  private volatile Map<Integer, State> lastKnown = Map.of();

  public KeystoreRewrite(
      DataSource maintainer, Clock clock, MeterRegistry registry, Duration lockTimeout) {
    this(maintainer, clock, registry, lockTimeout, DEFAULT_RETRY_INTERVAL, DURATION_CEILING);
  }

  public KeystoreRewrite(
      DataSource maintainer,
      Clock clock,
      MeterRegistry registry,
      Duration lockTimeout,
      Duration retryInterval,
      Duration durationCeiling) {
    this(
        maintainer,
        clock,
        registry,
        lockTimeout,
        retryInterval,
        durationCeiling,
        new KeystoreWalCycle(maintainer, clock, registry, lockTimeout, retryInterval));
  }

  /**
   * Com o ciclo de WAL dado. Sem ciclo ({@code null}), a rodada só reescreve: é o controle do teste
   * que prova que o anel do WAL guarda a chave; a configuração do {@code worker} sempre passa um.
   */
  public KeystoreRewrite(
      DataSource maintainer,
      Clock clock,
      MeterRegistry registry,
      Duration lockTimeout,
      Duration retryInterval,
      Duration durationCeiling,
      @Nullable KeystoreWalCycle walCycle) {
    this.maintainer = maintainer;
    this.walCycle = walCycle;
    this.clock = clock;
    this.registry = registry;
    this.lockTimeout = lockTimeout;
    this.retryInterval = retryInterval;
    this.durationCeiling = durationCeiling;
    this.states = new SignerKeyRewriteRepository(maintainer, lockTimeout);
    this.verifier = new KeystorePartitionVerifier(maintainer, registry, lockTimeout);
    this.started = clock.instant();
    for (int remainder = 0; remainder < SignerKeyPartition.MODULUS; remainder++) {
      overdueGauge(Integer.toString(remainder));
    }
    this.clockAnomaly = new ClockAnomaly(registry, "keystore_rewrite");
    this.roundLastSuccess =
        new LastSuccessGauge(
            registry,
            clock,
            ROUND_LAST_SUCCESS_METRIC,
            "Instante do fim da última rodada diária da reescrita, em segundos desde a época",
            Tags.empty());
  }

  /**
   * Publica, na subida, os instantes gravados no keystore: o da rodada do dia, o de cada partição e
   * o do ciclo de WAL. Com o keystore fora do ar, as séries ficam ausentes até a primeira rodada
   * que o ler.
   */
  public void publishLastSuccesses() {
    try {
      Map<Integer, State> known = states.states();
      checkClock(known);
      publish(known);
      if (walCycle != null) {
        walCycle.publishLastSuccess();
      }
    } catch (SQLException | RuntimeException e) {
      // Só a classe: a mensagem pode trazer detalhe do banco
      LOG.warn("keystore last successes not read at startup: {}", e.getClass().getName());
    }
  }

  /** Rodada agendada: reescreve as partições com a última reescrita de 23 h ou mais. */
  public Round run() {
    return round(false);
  }

  /** Reescreve agora todas as partições, sem olhar o estado gravado. */
  public Round rewriteNow() {
    return round(true);
  }

  private Round round(boolean force) {
    Optional<List<Finding>> verification = verify();
    boolean verified = verification.isPresent();
    List<Finding> findings = verification.orElse(List.of());
    List<SignerKeyPartition> partitions;
    Map<Integer, State> known;
    try {
      partitions = partitions();
      known = new TreeMap<>(states.states());
    } catch (SQLException e) {
      LOG.atWarn()
          .addKeyValue("sql_state", state(e))
          .log("keystore signer_key rewrite could not read its partitions: SQLSTATE {}", state(e));
      return new Round(
          List.of(), verified, findings, overdue(List.of(), unreachable()), walCycle());
    }
    checkClock(known);
    List<PartitionResult> results = new ArrayList<>();
    for (SignerKeyPartition partition : partitions) {
      State state = partition.expected() ? known.get(partition.remainder()) : null;
      if (!force && !due(state, clock.instant())) {
        results.add(new PartitionResult(partition, Outcome.SKIPPED));
        continue;
      }
      Outcome outcome = rewrite(partition);
      results.add(new PartitionResult(partition, outcome));
      State recorded = record(partition, state, outcome);
      if (recorded != null) {
        known.put(partition.remainder(), recorded);
      }
    }
    lastKnown = Map.copyOf(known);
    publish(known);
    Set<String> overdue = overdue(partitions, known);
    return new Round(List.copyOf(results), verified, findings, overdue, walCycle());
  }

  /** Ciclo de WAL depois das partições, se esta rodada tem um. */
  private Optional<KeystoreWalCycle.Result> walCycle() {
    return walCycle == null ? Optional.empty() : Optional.of(walCycle.run());
  }

  /**
   * Estado usado quando o keystore não responde: o último lido por esta instância, ou os 16 restos
   * sem reescrita conhecida, que contam da subida da instância.
   */
  private Map<Integer, State> unreachable() {
    if (!lastKnown.isEmpty()) {
      return lastKnown;
    }
    Map<Integer, State> unknown = new TreeMap<>();
    for (int remainder = 0; remainder < SignerKeyPartition.MODULUS; remainder++) {
      unknown.put(
          remainder, new State(remainder, Optional.empty(), Optional.empty(), 0, Optional.empty()));
    }
    return unknown;
  }

  /** Desvios da verificação de partições; vazio quando ela não concluiu. */
  private Optional<List<Finding>> verify() {
    try {
      return Optional.of(verifier.verify());
    } catch (SQLException e) {
      LOG.atError()
          .addKeyValue("alert", KeystorePartitionVerifier.ALERT)
          .addKeyValue("sql_state", state(e))
          .log(
              "{}: keystore signer_key partition check did not finish, SQLSTATE {}",
              KeystorePartitionVerifier.ALERT,
              state(e));
      return Optional.empty();
    }
  }

  private List<SignerKeyPartition> partitions() throws SQLException {
    try (Connection connection = KeystoreSessions.open(maintainer, lockTimeout)) {
      return SignerKeyPartition.list(connection);
    }
  }

  /** Um instante gravado no futuro, além da tolerância, soma uma anomalia por leitura do estado. */
  private void checkClock(Map<Integer, State> known) {
    Instant now = clock.instant();
    if (known.values().stream()
        .flatMap(state -> Stream.concat(state.lastSuccess().stream(), state.lastAttempt().stream()))
        .anyMatch(at -> ClockAnomaly.ahead(at, now))) {
      clockAnomaly.record();
    }
  }

  /**
   * A partição é devida. Um instante no futuro além da tolerância conta como vencido: a data dele
   * não diz quando foi a última reescrita, e esperar por ela pararia o controle.
   */
  private boolean due(@Nullable State state, Instant now) {
    if (state == null) {
      return true;
    }
    if (state.lastSuccess().isPresent()
        && !ClockAnomaly.elapsed(state.lastSuccess().get(), now, MIN_INTERVAL)) {
      return false;
    }
    return state.consecutiveFailures() == 0
        || state.lastAttempt().isEmpty()
        || ClockAnomaly.elapsed(state.lastAttempt().get(), now, retryInterval);
  }

  /** Reescreve uma partição numa conexão própria, sem transação. */
  private Outcome rewrite(SignerKeyPartition partition) {
    String label = partition.label();
    long elapsed;
    try (Connection connection = KeystoreSessions.open(maintainer, lockTimeout);
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(true);
      long before = filenode(connection, partition);
      long begin = System.nanoTime();
      statement.execute("VACUUM (FULL, VERBOSE) " + partition.qualifiedTable());
      elapsed = System.nanoTime() - begin;
      long deadRows = deadRowsKept(statement.getWarnings());
      if (filenode(connection, partition) == before) {
        return failed(partition, Outcome.NOT_REWRITTEN, null);
      }
      int statistics = secretStatistics(connection, partition);
      if (statistics != 0) {
        registry.counter(STATISTICS_METRIC, tags(label)).increment();
        LOG.atError()
            .addKeyValue("alert", STATISTICS_ALERT)
            .addKeyValue(PARTITION_TAG, label)
            .addKeyValue("count", statistics)
            .log("{}: planner statistics hold secret keystore columns", STATISTICS_ALERT);
        return failed(partition, Outcome.SECRET_STATISTICS, null);
      }
      if (deadRows > 0) {
        registry.counter(DEAD_ROWS_METRIC, tags(label)).increment(deadRows);
        registry.counter(INCOMPLETE_METRIC, tags(label)).increment();
        LOG.atWarn()
            .addKeyValue(PARTITION_TAG, label)
            .addKeyValue("dead_rows_kept", deadRows)
            .log(
                "keystore signer_key partition {} rewrite kept {} dead row versions",
                label,
                deadRows);
        return failed(partition, Outcome.DEAD_ROWS_KEPT, null);
      }
    } catch (SQLException e) {
      return failed(
          partition, "55P03".equals(e.getSQLState()) ? Outcome.LOCK_TIMEOUT : Outcome.FAILED, e);
    }
    Timer.builder(DURATION_METRIC)
        .tags(tags(label))
        .serviceLevelObjectives(DURATION_CEILING)
        .register(registry)
        .record(elapsed, TimeUnit.NANOSECONDS);
    if (Duration.ofNanos(elapsed).compareTo(durationCeiling) > 0) {
      registry.counter(SLOW_METRIC, tags(label)).increment();
      LOG.atError()
          .addKeyValue("alert", SLOW_ALERT)
          .addKeyValue(PARTITION_TAG, label)
          .addKeyValue("duration_ms", TimeUnit.NANOSECONDS.toMillis(elapsed))
          .log("{}: signer_key partition {} held its lock above the ceiling", SLOW_ALERT, label);
    }
    LOG.atInfo()
        .addKeyValue(PARTITION_TAG, label)
        .addKeyValue("duration_ms", TimeUnit.NANOSECONDS.toMillis(elapsed))
        .log("keystore signer_key partition {} rewritten", label);
    return Outcome.REWRITTEN;
  }

  /** Grava o resultado da partição numa transação própria e devolve o estado novo. */
  private @Nullable State record(
      SignerKeyPartition partition, @Nullable State previous, Outcome outcome) {
    if (!partition.expected()) {
      return null;
    }
    Instant at = clock.instant();
    try {
      if (outcome == Outcome.REWRITTEN) {
        if (states.recordSuccess(partition.remainder(), at)) {
          return new State(
              partition.remainder(), Optional.of(at), Optional.of(at), 0, Optional.empty());
        }
      } else if (states.recordFailure(
          partition.remainder(), at, Objects.requireNonNull(outcome.errorCode()))) {
        return new State(
            partition.remainder(),
            previous == null ? Optional.empty() : previous.lastSuccess(),
            Optional.of(at),
            previous == null ? 1 : previous.consecutiveFailures() + 1,
            Optional.ofNullable(outcome.errorCode()));
      }
    } catch (SQLException e) {
      LOG.atWarn()
          .addKeyValue(PARTITION_TAG, partition.label())
          .addKeyValue("sql_state", state(e))
          .log("keystore signer_key rewrite state not recorded: SQLSTATE {}", state(e));
    }
    return previous;
  }

  /**
   * Publica o instante de cada partição com reescrita gravada e o da rodada do dia. Com os 16
   * restos reescritos em menos de 23 h, a rodada terminou no instante do último. Fora disso ela
   * está em curso ou tem partição atrasada, e o valor não muda; se o processo ainda não conhece
   * nenhum, porque acabou de subir, publica o instante da partição mais antiga, que não esconde a
   * idade de nenhuma. Se algum resto nunca teve reescrita bem-sucedida, ou tem uma datada do futuro
   * além da tolerância, não publica nada.
   */
  private void publish(Map<Integer, State> known) {
    known.forEach((remainder, state) ->
        state
            .lastSuccess()
            .ifPresent(at -> lastSuccessGauge(Integer.toString(remainder)).restored(at)));
    Instant now = clock.instant();
    List<Instant> successes =
        IntStream.range(0, SignerKeyPartition.MODULUS)
            .mapToObj(known::get)
            .filter(Objects::nonNull)
            .flatMap(state -> state.lastSuccess().stream())
            .filter(at -> !ClockAnomaly.ahead(at, now))
            .sorted()
            .toList();
    if (successes.size() < SignerKeyPartition.MODULUS) {
      return;
    }
    Instant oldest = successes.getFirst();
    Instant newest = successes.getLast();
    if (Duration.between(oldest, newest).compareTo(MIN_INTERVAL) < 0) {
      roundLastSuccess.restored(newest);
    } else {
      roundLastSuccess.restoredIfUnknown(oldest);
    }
  }

  /**
   * Confere a idade da última reescrita bem-sucedida de cada partição listada e de cada resto com
   * estado, e alerta as que têm 24 h ou mais, ou uma data no futuro. Sem reescrita gravada, a
   * referência é a subida da instância.
   */
  private Set<String> overdue(List<SignerKeyPartition> partitions, Map<Integer, State> known) {
    Map<String, Instant> reference = new TreeMap<>();
    for (SignerKeyPartition partition : partitions) {
      reference.put(partition.label(), started);
    }
    known.forEach((remainder, state) ->
        reference.put(Integer.toString(remainder), state.lastSuccess().orElse(started)));
    Instant now = clock.instant();
    Set<String> overdue = new TreeSet<>();
    reference.forEach((label, last) -> {
      boolean late = ClockAnomaly.elapsed(last, now, OVERDUE_AFTER);
      overdueGauge(label).set(late ? 1 : 0);
      if (late) {
        overdue.add(label);
        registry.counter(OVERDUE_METRIC, tags(label)).increment();
        LOG.atError()
            .addKeyValue("alert", OVERDUE_ALERT)
            .addKeyValue(PARTITION_TAG, label)
            .log(
                "{}: no successful rewrite of signer_key partition {} in 24 h",
                OVERDUE_ALERT,
                label);
      }
    });
    return overdue;
  }

  private Outcome failed(SignerKeyPartition partition, Outcome outcome, @Nullable SQLException e) {
    String label = partition.label();
    registry.counter(FAILURES_METRIC, tags(label)).increment();
    String sqlState = e == null ? "none" : state(e);
    LOG.atWarn()
        .addKeyValue(PARTITION_TAG, label)
        .addKeyValue("outcome", outcome.name())
        .addKeyValue("sql_state", sqlState)
        .log(
            "keystore signer_key partition {} rewrite failed: {} with SQLSTATE {}",
            label,
            outcome.name(),
            sqlState);
    return outcome;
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

  private static long filenode(Connection connection, SignerKeyPartition partition)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT pg_catalog.pg_relation_filenode(?::regclass)")) {
      statement.setString(1, partition.qualifiedTable());
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }

  /**
   * Linhas de estatística e alvos diferentes de 0 nas colunas secretas da pai, da partição e da
   * {@code kek}, só a contagem.
   */
  private static int secretStatistics(Connection connection, SignerKeyPartition partition)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT public.secret_column_statistics(?::regclass)")) {
      statement.setString(1, partition.qualifiedTable());
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getInt(1);
      }
    }
  }

  private static String state(SQLException e) {
    return e.getSQLState() == null ? "none" : e.getSQLState();
  }

  private static Tags tags(String label) {
    return Tags.of(PARTITION_TAG, label);
  }

  private LastSuccessGauge lastSuccessGauge(String label) {
    return lastSuccessGauges.computeIfAbsent(
        label,
        key ->
            new LastSuccessGauge(
                registry,
                clock,
                LAST_SUCCESS_METRIC,
                "Instante da última reescrita da partição, em segundos desde a época",
                tags(key)));
  }

  private AtomicLong overdueGauge(String label) {
    return overdueGauges.computeIfAbsent(label, key -> gauge(OVERDUE_FLAG_METRIC, key));
  }

  /** Medidor com referência forte: o valor não some quando a rodada termina. */
  private AtomicLong gauge(String name, String label) {
    AtomicLong value = new AtomicLong();
    Gauge.builder(name, value, AtomicLong::get)
        .tags(tags(label))
        .strongReference(true)
        .register(registry);
    return value;
  }

  @Override
  public String toString() {
    return "KeystoreRewrite";
  }
}
