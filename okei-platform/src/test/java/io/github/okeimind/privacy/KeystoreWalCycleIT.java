package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite.Round;
import io.github.okeimind.privacy.internal.keys.KeystoreWalCycle;
import io.github.okeimind.privacy.internal.keys.KeystoreWalCycle.Outcome;
import io.github.okeimind.privacy.internal.keys.KeystoreWalCycle.Result;
import io.github.okeimind.shared.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Ciclo de WAL do keystore depois da rodada da reescrita, pelo papel {@code ks_maintainer} e sem
 * superusuário: batimento, troca de segmento e {@code CHECKPOINT} até K trocas e a conferência do
 * {@code pg_wal}. A busca dos 60 bytes da {@code wrapped_key} destruída é feita pelo teste, como
 * administrador, nos arquivos do {@code pg_wal} copiados do contêiner (por arquivo, nunca por
 * argumento de processo). O keystore de teste não tem standby: o prazo do standby não tem teste
 * aqui. Relógio simulado; durações e WAL medidos vão para {@code target/keystore-wal-cycle.txt} e
 * não são critério.
 */
@Testcontainers
class KeystoreWalCycleIT {

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @TempDir static Path directory;

  private static final Path REPORT = Path.of("target", "keystore-wal-cycle.txt");
  private static final String SLOT = "okei_wal_cycle_probe";
  private static final long SEGMENT_MB = 16;

  private static KeystorePostgres keystore;
  private static KeystorePartitions partitions;
  private static DataSource app;
  private static DataSource maintainer;
  private static KmsPort kms;

  private MutableClock clock;

  @BeforeAll
  static void start() throws Exception {
    keystore = KeystorePostgres.migrate(KEYSTORE);
    partitions = new KeystorePartitions(keystore);
    app = dataSource("ks_app");
    maintainer = dataSource("ks_maintainer");
    kms = TestMasterKeys.write(directory.resolve("kms")).kms();
    admin("CREATE SCHEMA IF NOT EXISTS scratch");
    admin("CREATE TABLE IF NOT EXISTS scratch.burst (payload text)");
    Files.createDirectories(REPORT.getParent());
    Files.writeString(REPORT, "");
  }

  @BeforeEach
  void freshState() {
    clock = new MutableClock(Instant.parse("2026-12-13T03:00:00Z"), ZoneOffset.UTC);
    resetState();
  }

  @AfterEach
  void restoreServer() {
    admin(
        "SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots"
            + " WHERE slot_name = '"
            + SLOT
            + "'");
    admin("ALTER SYSTEM SET max_wal_size = '" + KeystorePostgres.MAX_WAL_SIZE + "'");
    admin("ALTER SYSTEM RESET min_wal_size");
    admin("SELECT pg_reload_conf()");
  }

  private static void resetState() {
    admin(
        "UPDATE public.signer_key_rewrite SET last_success_at = NULL, last_attempt_at = NULL,"
            + " consecutive_failures = 0, last_error_code = NULL");
    admin(
        "UPDATE public.maintenance_run SET pending_since = NULL, succeeded_at = NULL, beat = 0"
            + " WHERE task = 'wal_cycle'");
  }

  // Ataque (a): chave destruída no pg_wal do primário

  /**
   * Controle e ciclo, com dois valores de {@code max_wal_size}. Depois de uma rajada de escrita que
   * faz o anel crescer, uma chave é destruída e a rodada roda sem o ciclo: depois de uma troca com
   * {@code CHECKPOINT}, como o servidor faria sozinho, os 60 bytes estão num segmento reciclado,
   * com nome à frente do atual. Em seguida o ciclo roda, o número de trocas segue o K lido do
   * servidor e nenhum arquivo do {@code pg_wal} traz os bytes.
   */
  @ParameterizedTest
  @ValueSource(ints = {64, 128})
  void withoutTheCycleARecycledSegmentKeepsTheKeyAndTheCycleRemovesIt(int maxWalMb)
      throws Exception {
    setMaxWalSize(maxWalMb);
    long expectedRing = maxWalMb / SEGMENT_MB + 2;
    burst(maxWalMb * 2);
    byte[] wrapped = createAndDestroyKey();

    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    Round round = rewriteWithoutCycle(registry).run();
    assertThat(round.allRewritten()).isTrue();
    assertThat(round.walCycle()).isEmpty();
    assertThat(walCycleRow().pendingSince()).isEqualTo(clock.instant());
    admin("SELECT pg_switch_wal()");
    admin("CHECKPOINT");
    String current = currentSegment();
    List<String> holding = walFilesContaining(wrapped);
    record(
        "max_wal_size "
            + maxWalMb
            + " MB sem ciclo: "
            + holding.size()
            + " arquivo(s) com a chave, à frente do atual: "
            + holding.stream().filter(name -> name.compareTo(current) > 0).count()
            + ", arquivos no pg_wal: "
            + walFiles().size());
    assertThat(holding).as("o anel guarda a chave sem o ciclo").isNotEmpty();
    assertThat(holding)
        .as("a chave fica num segmento reciclado, com nome à frente do atual")
        .anyMatch(name -> name.compareTo(current) > 0);

    long beatBefore = walCycleRow().beat();
    long started = System.nanoTime();
    Result result = cycle(registry).run();
    long millis = Duration.ofNanos(System.nanoTime() - started).toMillis();
    record(
        "max_wal_size "
            + maxWalMb
            + " MB com ciclo: K "
            + result.ring()
            + ", trocas "
            + result.switches()
            + ", batimentos "
            + (walCycleRow().beat() - beatBefore)
            + ", "
            + millis
            + " ms");

    assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
    assertThat(result.ring()).isEqualTo(expectedRing).isEqualTo(ringFromServer());
    assertThat(result.switches()).isGreaterThanOrEqualTo(expectedRing);
    assertThat(walCycleRow().beat() - beatBefore).isGreaterThanOrEqualTo(expectedRing);
    assertThat(walFilesContaining(wrapped)).as("nenhum arquivo do pg_wal com a chave").isEmpty();
    assertThat(registry.get(KeystoreWalCycle.RING_METRIC).gauge().value()).isEqualTo(expectedRing);
  }

  /**
   * A rodada com o ciclo, no {@code max_wal_size} do keystore de teste: o batimento sobe de K ou
   * mais, as trocas são pelo menos o K lido do servidor naquele momento, a linha volta a {@code
   * pending_since} nulo com {@code succeeded_at} no instante do relógio, e nenhum arquivo do {@code
   * pg_wal} traz a chave.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {"2026-12-13T03:00:00Z", "2026-12-13T03:00:00.500Z", "2026-12-13T03:00:00.123456Z"})
  void roundWithTheCycleConcludesAndLeavesNoCopyInThePrimaryWal(String start) throws Exception {
    clock.set(Instant.parse(start));
    byte[] wrapped = createAndDestroyKey();
    long ring = ringFromServer();

    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    Round round = rewrite(registry).run();

    assertThat(round.allRewritten()).isTrue();
    Result result = round.walCycle().orElseThrow();
    assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
    assertThat(result.ring()).isEqualTo(ring);
    assertThat(result.switches()).isGreaterThanOrEqualTo(ring);
    assertThat(result.pendingSince()).isEmpty();
    assertThat(result.overdue()).isFalse();
    WalCycleRow row = walCycleRow();
    assertThat(row.pendingSince()).isNull();
    assertThat(row.succeededAt()).isEqualTo(clock.instant());
    assertThat(row.beat()).isGreaterThanOrEqualTo(ring);
    assertThat(registry.get(KeystoreWalCycle.SWITCHES_METRIC).counter().count())
        .isEqualTo((double) result.switches());
    assertThat(registry.get(KeystoreWalCycle.LAST_SUCCESS_METRIC).gauge().value())
        .isEqualTo((double) clock.instant().getEpochSecond());
    assertThat(walFilesContaining(wrapped)).isEmpty();

    // A rodada seguinte, sem partição vencida, não pede nem faz ciclo.
    clock.advance(Duration.ofMinutes(15));
    Round next = rewrite(new SimpleMeterRegistry()).run();
    assertThat(next.rewritten()).isEmpty();
    assertThat(next.walCycle().orElseThrow().outcome()).isEqualTo(Outcome.NOT_PENDING);
    assertThat(walCycleRow().beat()).isEqualTo(row.beat());
  }

  // Ataque (c): rodada e ciclo interrompidos

  /**
   * O processo morre depois da última partição e antes do ciclo: o pedido sobrevive, e a execução
   * seguinte, depois que o ShedLock expira, faz o ciclo inteiro sem reescrever as partições.
   */
  @Test
  void crashBeforeTheCycleLeavesItPendingAndTheNextRunDoesTheWholeCycle() throws Exception {
    byte[] wrapped = createAndDestroyKey();

    assertThatThrownBy(() -> rewrite(new SimpleMeterRegistry(), crashing("SET beat", 1)).run())
        .isInstanceOf(Crash.class);
    Instant endOfRound = clock.instant();
    assertThat(walCycleRow().pendingSince()).isEqualTo(endOfRound);
    assertThat(walCycleRow().beat()).isZero();

    assertNextRunRedoesTheCycleWithoutRewriting(wrapped, endOfRound);
  }

  /** O processo morre no meio do ciclo, depois de duas trocas. */
  @Test
  void crashInTheMiddleOfTheCycleMakesTheNextRunDoItAgainFromTheStart() throws Exception {
    byte[] wrapped = createAndDestroyKey();

    assertThatThrownBy(() -> rewrite(new SimpleMeterRegistry(), crashing("pg_switch_wal", 3)).run())
        .isInstanceOf(Crash.class);
    Instant endOfRound = clock.instant();
    assertThat(walCycleRow().pendingSince()).isEqualTo(endOfRound);
    assertThat(walCycleRow().beat()).isEqualTo(3);

    assertNextRunRedoesTheCycleWithoutRewriting(wrapped, endOfRound);
  }

  /** O servidor derruba a sessão do ciclo antes da terceira troca. */
  @Test
  void serverKillingTheCycleSessionLeavesItPendingAndTheNextRunConcludes() throws Exception {
    byte[] wrapped = createAndDestroyKey();

    Round round = rewrite(new SimpleMeterRegistry(), terminatingAt(3)).run();

    assertThat(round.allRewritten()).isTrue();
    Result result = round.walCycle().orElseThrow();
    assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
    assertThat(result.switches()).isEqualTo(2);
    Instant endOfRound = clock.instant();
    assertThat(result.pendingSince()).contains(endOfRound);
    assertThat(walCycleRow().pendingSince()).isEqualTo(endOfRound);

    assertNextRunRedoesTheCycleWithoutRewriting(wrapped, endOfRound);
  }

  private void assertNextRunRedoesTheCycleWithoutRewriting(byte[] wrapped, Instant endOfRound)
      throws Exception {
    Map<String, Long> before = partitions.relfilenodes();
    clock.advance(Duration.ofMinutes(31));
    long ring = ringFromServer();

    Round next = rewrite(new SimpleMeterRegistry()).run();

    assertThat(next.rewritten()).isEmpty();
    assertThat(partitions.relfilenodes()).isEqualTo(before);
    Result result = next.walCycle().orElseThrow();
    assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
    assertThat(result.switches()).isGreaterThanOrEqualTo(ring);
    WalCycleRow row = walCycleRow();
    assertThat(row.pendingSince()).isNull();
    assertThat(row.succeededAt()).isEqualTo(clock.instant()).isAfter(endOfRound);
    assertThat(walFilesContaining(wrapped)).isEmpty();
  }

  // Segmento retido e alerta

  /**
   * Um slot físico de teste, com reserva imediata antes da destruição, segura os segmentos antigos:
   * o ciclo fica pendente e é tentado de novo no intervalo da nova tentativa. O alerta não sai com
   * 23 h 59 min 59 s contadas do fim da rodada e sai com 24 h 00 min 01 s; ele para quando o slot
   * sai e a nova tentativa conclui, o flag volta a falso e o instante da última conclusão sobe.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {"2026-12-13T03:00:00Z", "2026-12-13T03:00:00.500Z", "2026-12-13T03:00:00.123456Z"})
  void retainedSegmentKeepsTheCyclePendingAndAlertsAfter24Hours(String start) throws Exception {
    clock.set(Instant.parse(start));
    admin("SELECT pg_create_physical_replication_slot('" + SLOT + "', true)");
    byte[] wrapped = createAndDestroyKey();
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry);

    Round round = rewrite.run();
    Instant endOfRound = clock.instant();
    Result first = round.walCycle().orElseThrow();
    assertThat(first.outcome()).isEqualTo(Outcome.RETAINED);
    assertThat(first.switches()).isGreaterThanOrEqualTo(ringFromServer());
    assertThat(walCycleRow().pendingSince()).isEqualTo(endOfRound);
    assertThat(walCycleRow().succeededAt()).isNull();
    assertThat(overdueFlag(registry)).isZero();

    // Dentro do intervalo da nova tentativa, o ciclo não roda de novo.
    clock.advance(Duration.ofMinutes(14));
    long beat = walCycleRow().beat();
    assertThat(rewrite.run().walCycle().orElseThrow().outcome()).isEqualTo(Outcome.WAITING_RETRY);
    assertThat(walCycleRow().beat()).isEqualTo(beat);

    clock.set(endOfRound.plus(Duration.ofHours(24)).minusSeconds(1));
    Result almost = rewrite.run().walCycle().orElseThrow();
    assertThat(almost.outcome()).isEqualTo(Outcome.RETAINED);
    assertThat(almost.overdue()).isFalse();
    assertThat(overdueFlag(registry)).isZero();
    assertThat(walFilesContaining(wrapped)).as("o slot segura a chave").isNotEmpty();

    // Dois segundos depois da tentativa anterior: o ciclo espera o intervalo, e o alerta sai.
    clock.set(endOfRound.plus(Duration.ofHours(24)).plusSeconds(1));
    Result late = rewrite.run().walCycle().orElseThrow();
    assertThat(late.outcome()).isEqualTo(Outcome.WAITING_RETRY);
    assertThat(late.overdue()).isTrue();
    assertThat(overdueFlag(registry)).isEqualTo(1);
    assertThat(registry.get(KeystoreWalCycle.OVERDUE_METRIC).counter().count()).isEqualTo(1);
    assertThat(registry.find(KeystoreWalCycle.LAST_SUCCESS_METRIC).gauge())
        .as("sem ciclo concluído, a série não existe")
        .isNull();

    admin("SELECT pg_drop_replication_slot('" + SLOT + "')");
    clock.advance(KeystoreRewrite.DEFAULT_RETRY_INTERVAL);
    Result done = rewrite.run().walCycle().orElseThrow();
    assertThat(done.outcome()).isEqualTo(Outcome.COMPLETED);
    assertThat(done.overdue()).isFalse();
    assertThat(overdueFlag(registry)).isZero();
    assertThat(registry.get(KeystoreWalCycle.LAST_SUCCESS_METRIC).gauge().value())
        .isEqualTo((double) clock.instant().getEpochSecond());
    assertThat(walCycleRow().pendingSince()).isNull();
    assertThat(walCycleRow().succeededAt()).isEqualTo(clock.instant());
    assertThat(walFilesContaining(wrapped)).isEmpty();
  }

  // Apoio

  private static DataSource dataSource(String role) throws SQLException {
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(keystore.jdbcUrl());
    dataSource.setUser(role);
    dataSource.setPassword(keystore.passwordOf(role));
    return dataSource;
  }

  private KeystoreRewrite rewrite(SimpleMeterRegistry registry) {
    return rewrite(registry, maintainer);
  }

  private KeystoreRewrite rewrite(SimpleMeterRegistry registry, DataSource source) {
    return new KeystoreRewrite(source, clock, registry, KeystoreRewrite.DEFAULT_LOCK_TIMEOUT);
  }

  private KeystoreRewrite rewriteWithoutCycle(SimpleMeterRegistry registry) {
    return new KeystoreRewrite(
        maintainer,
        clock,
        registry,
        KeystoreRewrite.DEFAULT_LOCK_TIMEOUT,
        KeystoreRewrite.DEFAULT_RETRY_INTERVAL,
        KeystoreRewrite.DURATION_CEILING,
        null);
  }

  private KeystoreWalCycle cycle(SimpleMeterRegistry registry) {
    return new KeystoreWalCycle(
        maintainer,
        clock,
        registry,
        KeystoreRewrite.DEFAULT_LOCK_TIMEOUT,
        KeystoreRewrite.DEFAULT_RETRY_INTERVAL);
  }

  /** Cria uma chave, destrói pelo repositório do keystore e devolve os 60 bytes dela. */
  private byte[] createAndDestroyKey() throws SQLException {
    KeyService keys = new KeyService(new JdbcSignerKeyRepository(app), kms, clock);
    UUID keyRef = keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    byte[] wrapped = partitions.wrappedKey(keyRef);
    assertThat(wrapped).hasSize(60);
    new JdbcSignerKeyRepository(app)
        .destroy(new Tombstone(keyRef, clock.instant(), DestructionReason.RETENTION), () -> {});
    return wrapped;
  }

  /**
   * Escreve cerca de {@code megabytes} MB de WAL, com checkpoints no caminho, e esvazia a tabela.
   */
  private static void burst(long megabytes) {
    long rows = megabytes * 1024;
    for (long done = 0; done < rows; done += 16_384) {
      admin(
          "INSERT INTO scratch.burst SELECT repeat(md5(g::text), 30) FROM generate_series(1,"
              + Math.min(16_384, rows - done)
              + ") g");
    }
    admin("CHECKPOINT");
    admin("TRUNCATE scratch.burst");
  }

  /**
   * {@code max_wal_size} e {@code min_wal_size} iguais: o servidor guarda à frente todo segmento
   * reciclado que cabe no anel, em vez de apagar os que passam da estimativa de distância entre
   * checkpoints. É o pior caso para a chave, e o controle não depende do histórico do servidor.
   */
  private static void setMaxWalSize(int megabytes) {
    admin("ALTER SYSTEM SET min_wal_size = '" + megabytes + "MB'");
    admin("ALTER SYSTEM SET max_wal_size = '" + megabytes + "MB'");
    admin("SELECT pg_reload_conf()");
  }

  /** K pela fórmula, com os valores do servidor, lidos pelo administrador. */
  private static long ringFromServer() throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT ceil((pg_size_bytes(current_setting('max_wal_size'))"
                    + " + pg_size_bytes(current_setting('wal_keep_size')))::numeric"
                    + " / pg_size_bytes(current_setting('wal_segment_size')))::bigint + 2")) {
      result.next();
      return result.getLong(1);
    }
  }

  private static String currentSegment() throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery("SELECT pg_walfile_name(pg_current_wal_insert_lsn())")) {
      result.next();
      return result.getString(1);
    }
  }

  private static List<String> walFiles() throws SQLException {
    List<String> files = new ArrayList<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery("SELECT name FROM pg_ls_waldir() ORDER BY 1")) {
      while (result.next()) {
        files.add(result.getString(1));
      }
    }
    return files;
  }

  /**
   * Arquivos do {@code pg_wal} que trazem os bytes, copiados do contêiner um a um pelo
   * administrador do teste.
   */
  private static List<String> walFilesContaining(byte[] needle) throws Exception {
    String dataDirectory;
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery("SHOW data_directory")) {
      result.next();
      dataDirectory = result.getString(1);
    }
    List<String> found = new ArrayList<>();
    for (String name : walFiles()) {
      byte[] content =
          KEYSTORE.copyFileFromContainer(
              dataDirectory + "/pg_wal/" + name, stream -> stream.readAllBytes());
      if (KeystorePartitions.contains(content, needle)) {
        found.add(name);
      }
    }
    return found;
  }

  record WalCycleRow(Instant pendingSince, Instant succeededAt, long beat) {}

  private static WalCycleRow walCycleRow() throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT pending_since, succeeded_at, beat FROM maintenance_run"
                    + " WHERE task = 'wal_cycle'")) {
      assertThat(result.next()).isTrue();
      return new WalCycleRow(
          instant(result.getTimestamp(1)), instant(result.getTimestamp(2)), result.getLong(3));
    }
  }

  private static Instant instant(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toInstant();
  }

  private static double overdueFlag(SimpleMeterRegistry registry) {
    return registry.get(KeystoreWalCycle.OVERDUE_FLAG_METRIC).gauge().value();
  }

  private static void record(String line) throws Exception {
    Files.writeString(REPORT, line + "\n", StandardOpenOption.APPEND);
  }

  private static void admin(String sql) {
    keystore.executeAsAdmin(sql);
  }

  /** Queda do processo: um {@link Error}, que o job não trata. */
  static final class Crash extends Error {
    private static final long serialVersionUID = 1L;

    Crash() {
      super("process died");
    }
  }

  /** {@code ks_maintainer} que morre na execução de número {@code n} de um comando com o trecho. */
  private static DataSource crashing(String fragment, int n) {
    AtomicInteger calls = new AtomicInteger();
    return intercepting((sql, connection) -> {
      if (sql.contains(fragment) && calls.incrementAndGet() == n) {
        throw new Crash();
      }
    });
  }

  /**
   * {@code ks_maintainer} cuja sessão o servidor derruba ({@code pg_terminate_backend}, pelo
   * administrador) antes da troca de número {@code n}.
   */
  private static DataSource terminatingAt(int n) {
    AtomicInteger calls = new AtomicInteger();
    return intercepting((sql, connection) -> {
      if (sql.contains("pg_switch_wal") && calls.incrementAndGet() == n) {
        int pid;
        try (Statement statement = connection.createStatement();
            ResultSet result = statement.executeQuery("SELECT pg_backend_pid()")) {
          result.next();
          pid = result.getInt(1);
        }
        admin("SELECT pg_terminate_backend(" + pid + ", 10000)");
      }
    });
  }

  @FunctionalInterface
  private interface BeforeExecute {
    void accept(String sql, Connection connection) throws SQLException;
  }

  /** Chama {@code hook} antes de cada execução de comando, com o SQL e a conexão real. */
  private static DataSource intercepting(BeforeExecute hook) {
    return (DataSource)
        Proxy.newProxyInstance(
            KeystoreWalCycleIT.class.getClassLoader(),
            new Class<?>[] {DataSource.class},
            (proxy, method, args) -> {
              Object result = invoke(maintainer, method, args);
              if (result instanceof Connection connection) {
                return interceptingConnection(connection, hook);
              }
              return result;
            });
  }

  private static Connection interceptingConnection(Connection connection, BeforeExecute hook) {
    return (Connection)
        Proxy.newProxyInstance(
            KeystoreWalCycleIT.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              Object result = invoke(connection, method, args);
              if (result instanceof PreparedStatement prepared) {
                String sql = (String) args[0];
                return Proxy.newProxyInstance(
                    KeystoreWalCycleIT.class.getClassLoader(),
                    new Class<?>[] {PreparedStatement.class},
                    (inner, call, values) -> {
                      if (call.getName().startsWith("execute")) {
                        hook.accept(sql, connection);
                      }
                      return invoke(prepared, call, values);
                    });
              }
              if (result instanceof Statement statement) {
                return Proxy.newProxyInstance(
                    KeystoreWalCycleIT.class.getClassLoader(),
                    new Class<?>[] {Statement.class},
                    (inner, call, values) -> {
                      if (call.getName().startsWith("execute")
                          && values != null
                          && values[0] instanceof String sql) {
                        hook.accept(sql, connection);
                      }
                      return invoke(statement, call, values);
                    });
              }
              return result;
            });
  }

  private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args)
      throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }
}
