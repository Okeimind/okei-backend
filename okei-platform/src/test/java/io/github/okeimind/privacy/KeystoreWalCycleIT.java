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
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
 * argumento de processo), e reconhece a chave cortada numa divisa do WAL ({@link WalPages}). O
 * keystore de teste não tem standby: o prazo do standby não tem teste aqui. Relógio simulado;
 * durações e WAL medidos vão para {@code target/keystore-wal-cycle.txt} e não são critério.
 */
@Testcontainers
class KeystoreWalCycleIT {

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @TempDir static Path directory;

  private static final Path REPORT = Path.of("target", "keystore-wal-cycle.txt");
  private static final String SLOT = "okei_wal_cycle_probe";
  private static final long SEGMENT_MB = 16;
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final Duration APP_AHEAD = Duration.ofHours(1);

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
    // Uma hora à frente do banco: o que vier do relógio da aplicação aparece no teste.
    clock =
        new MutableClock(
            Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(APP_AHEAD), ZoneOffset.UTC);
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
    keystore.setWalCycle("NULL", "NULL");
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
    leaveRoomInTheRing(maxWalMb);
    byte[] wrapped = createAndDestroyKey();

    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    Round round = rewriteWithoutCycle(registry).run();
    assertThat(round.allRewritten()).isTrue();
    assertThat(round.walCycle()).isEmpty();
    assertDatabaseNow(walCycleRow().pendingSince());
    assertThat(walFilesContaining(wrapped))
        .as("a busca acha a chave no segmento em que ela foi gravada")
        .isNotEmpty();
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
   * O segredo gravado de propósito numa divisa do WAL, entre duas páginas ou entre dois arquivos: a
   * busca por bytes seguidos não o acha, a do teste acha, no segmento em que foi gravado e depois
   * de reciclado, e o ciclo tira as duas partes. Quem grava é o {@code pg_logical_emit_message}: o
   * cabeçalho entra no meio de qualquer registro, e o tamanho dele é sempre o mesmo, o que deixa
   * acertar a posição.
   */
  @ParameterizedTest
  @EnumSource(Boundary.class)
  void secretCutByAWalBoundaryIsFoundAlsoInARecycledSegmentAndTheCycleRemovesIt(Boundary boundary)
      throws Exception {
    setMaxWalSize(64);
    leaveRoomInTheRing(64);
    byte[] secret = new byte[60];
    RANDOM.nextBytes(secret);

    writeAcross(boundary, secret);

    assertThat(walFilesMatching(file -> KeystorePartitions.contains(file, secret)))
        .as("bytes seguidos")
        .isEmpty();
    assertThat(walFilesContaining(secret))
        .as("arquivos com o segredo ou metade dele")
        .hasSizeBetween(1, boundary == Boundary.SEGMENT ? 2 : 1);

    admin("SELECT pg_switch_wal()");
    admin("CHECKPOINT");
    String current = currentSegment();
    assertThat(walFilesMatching(file -> KeystorePartitions.contains(file, secret))).isEmpty();
    assertThat(walFilesContaining(secret))
        .as("num segmento reciclado, com nome à frente do atual")
        .isNotEmpty()
        .allMatch(name -> name.compareTo(current) > 0);

    admin(REQUEST);
    assertThat(cycle(new SimpleMeterRegistry()).run().outcome()).isEqualTo(Outcome.COMPLETED);
    assertThat(walFilesContaining(secret)).isEmpty();
  }

  /**
   * Com o anel já maior que o {@code max_wal_size}, o servidor apaga o segmento da chave em vez de
   * reciclá-lo, e o controle não teria o que achar. É o que a preparação do controle evita: depois
   * dela, o mesmo caminho recicla.
   */
  @Test
  void ringLargerThanTheLimitDropsTheSegmentAndThePreparationMakesItRecycle() throws Exception {
    setMaxWalSize(256);
    advanceWal(16);
    admin("CHECKPOINT");
    setMaxWalSize(64);
    assertThat(segmentsAhead()).as("anel do limite antigo").isGreaterThan(keptAhead(64) + 1);

    byte[] dropped = createAndDestroyKey();
    assertThat(walFilesContaining(dropped)).as("antes do checkpoint").isNotEmpty();
    admin("SELECT pg_switch_wal()");
    admin("CHECKPOINT");
    assertThat(walFilesContaining(dropped)).as("segmento apagado").isEmpty();

    leaveRoomInTheRing(64);
    byte[] recycled = createAndDestroyKey();
    admin("SELECT pg_switch_wal()");
    admin("CHECKPOINT");
    String current = currentSegment();
    assertThat(walFilesContaining(recycled))
        .as("segmento reciclado")
        .isNotEmpty()
        .allMatch(name -> name.compareTo(current) > 0);
  }

  /**
   * A rodada com o ciclo, no {@code max_wal_size} do keystore de teste: o batimento sobe de K ou
   * mais, as trocas são pelo menos o K lido do servidor naquele momento, a linha volta a {@code
   * pending_since} nulo com {@code succeeded_at} na hora do banco, o gauge mostra esse instante, e
   * nenhum arquivo do {@code pg_wal} traz a chave.
   */
  @Test
  void roundWithTheCycleConcludesAndLeavesNoCopyInThePrimaryWal() throws Exception {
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
    assertDatabaseNow(row.succeededAt());
    assertThat(row.beat()).isGreaterThanOrEqualTo(ring);
    assertThat(registry.get(KeystoreWalCycle.SWITCHES_METRIC).counter().count())
        .isEqualTo((double) result.switches());
    assertThat(registry.get(KeystoreWalCycle.LAST_SUCCESS_METRIC).gauge().value())
        .isEqualTo((double) row.succeededAt().getEpochSecond());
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
    Instant endOfRound = walCycleRow().pendingSince();
    assertDatabaseNow(endOfRound);
    assertThat(walCycleRow().beat()).isZero();

    assertNextRunRedoesTheCycleWithoutRewriting(wrapped, endOfRound);
  }

  /** O processo morre no meio do ciclo, depois de duas trocas. */
  @Test
  void crashInTheMiddleOfTheCycleMakesTheNextRunDoItAgainFromTheStart() throws Exception {
    byte[] wrapped = createAndDestroyKey();

    assertThatThrownBy(() -> rewrite(new SimpleMeterRegistry(), crashing("pg_switch_wal", 3)).run())
        .isInstanceOf(Crash.class);
    Instant endOfRound = walCycleRow().pendingSince();
    assertDatabaseNow(endOfRound);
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
    Instant endOfRound = walCycleRow().pendingSince();
    assertDatabaseNow(endOfRound);
    assertThat(result.pendingSince()).contains(endOfRound);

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
    assertDatabaseNow(row.succeededAt());
    assertThat(row.succeededAt()).isAfter(endOfRound);
    assertThat(walFilesContaining(wrapped)).isEmpty();
  }

  // Segmento retido e alerta

  /**
   * Um slot físico de teste, com reserva imediata antes da destruição, segura os segmentos antigos:
   * o ciclo fica pendente e é tentado de novo no intervalo da nova tentativa. O alerta não sai com
   * 23 h 58 min contadas do pedido e sai com 24 h 00 min 01 s, pela hora do banco, com o relógio da
   * aplicação quase parado; ele para quando o slot sai e a nova tentativa conclui, o flag volta a
   * falso e o instante da última conclusão sobe.
   */
  @Test
  void retainedSegmentKeepsTheCyclePendingAndAlertsAfter24Hours() throws Exception {
    admin("SELECT pg_create_physical_replication_slot('" + SLOT + "', true)");
    byte[] wrapped = createAndDestroyKey();
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry);

    Round round = rewrite.run();
    Result first = round.walCycle().orElseThrow();
    assertThat(first.outcome()).isEqualTo(Outcome.RETAINED);
    assertThat(first.switches()).isGreaterThanOrEqualTo(ringFromServer());
    assertDatabaseNow(walCycleRow().pendingSince());
    assertThat(walCycleRow().succeededAt()).isNull();
    assertThat(overdueFlag(registry)).isZero();

    // Dentro do intervalo da nova tentativa, o ciclo não roda de novo.
    clock.advance(Duration.ofMinutes(14));
    long beat = walCycleRow().beat();
    assertThat(rewrite.run().walCycle().orElseThrow().outcome()).isEqualTo(Outcome.WAITING_RETRY);
    assertThat(walCycleRow().beat()).isEqualTo(beat);

    clock.advance(Duration.ofMinutes(1));
    keystore.setWalCycle("statement_timestamp() - interval '23 hours 58 minutes'", "NULL");
    Result almost = rewrite.run().walCycle().orElseThrow();
    assertThat(almost.outcome()).isEqualTo(Outcome.RETAINED);
    assertThat(almost.overdue()).isFalse();
    assertThat(overdueFlag(registry)).isZero();
    assertThat(walFilesContaining(wrapped)).as("o slot segura a chave").isNotEmpty();

    // O relógio da aplicação não andou: o ciclo espera o intervalo, e o alerta sai mesmo assim.
    keystore.setWalCycle("statement_timestamp() - interval '24 hours 1 second'", "NULL");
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
    assertDatabaseNow(walCycleRow().succeededAt());
    assertThat(registry.get(KeystoreWalCycle.LAST_SUCCESS_METRIC).gauge().value())
        .isEqualTo((double) walCycleRow().succeededAt().getEpochSecond());
    assertThat(walCycleRow().pendingSince()).isNull();
    assertThat(walFilesContaining(wrapped)).isEmpty();
  }

  // Duas instâncias no mesmo ciclo

  /**
   * Outra instância conclui o mesmo pedido um instante antes desta: o resultado é "já concluído",
   * sem falha, sem espera de nova tentativa e sem segunda conclusão na linha. Com um pedido novo
   * depois da conclusão da outra, ele fica pendente e a execução seguinte o atende.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void cycleCompletedByAnotherInstanceIsNotAFailure(boolean requestedAgain) throws Exception {
    admin(REQUEST);
    long completions = completions();
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicInteger calls = new AtomicInteger();
    DataSource late =
        intercepting((sql, connection) -> {
          if (sql.contains("SET completions") && calls.getAndIncrement() == 0) {
            admin(COMPLETE);
            if (requestedAgain) {
              admin(REQUEST);
            }
          }
        });
    KeystoreWalCycle cycle = cycle(registry, late);

    Result result = cycle.run();

    assertThat(result.outcome()).isEqualTo(Outcome.ALREADY_COMPLETED);
    assertThat(result.pendingSince().isPresent()).isEqualTo(requestedAgain);
    assertThat(result.overdue()).isFalse();
    assertThat(completions()).isEqualTo(completions + 1);
    assertThat(registry.find(KeystoreWalCycle.FAILURES_METRIC).counter()).isNull();
    assertThat(registry.get(KeystoreWalCycle.LAST_SUCCESS_METRIC).gauge().value())
        .isEqualTo((double) walCycleRow().succeededAt().getEpochSecond());

    assertThat(cycle.run().outcome())
        .isEqualTo(requestedAgain ? Outcome.COMPLETED : Outcome.NOT_PENDING);
    assertThat(walCycleRow().pendingSince()).isNull();
  }

  /** O gatilho responde {@code MR002} à conclusão sem pedido: é o mesmo caso, e não uma falha. */
  @Test
  void refusalOfASecondCompletionIsNotAFailure() throws Exception {
    admin(REQUEST);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    DataSource refused =
        intercepting((sql, connection) -> {
          if (sql.contains("SET completions")) {
            admin(COMPLETE);
            try (Statement statement = connection.createStatement()) {
              statement.execute(COMPLETE);
            }
          }
        });

    Result result = cycle(registry, refused).run();

    assertThat(result.outcome()).isEqualTo(Outcome.ALREADY_COMPLETED);
    assertThat(result.pendingSince()).isEmpty();
    assertThat(registry.find(KeystoreWalCycle.FAILURES_METRIC).counter()).isNull();
  }

  /** Conclusão gravada com o relógio do banco adiantado: não é publicada, e conta como anomalia. */
  @Test
  void completionInTheFutureOfTheDatabaseIsAnAnomalyUntilTheNextOne() throws Exception {
    keystore.setWalCycle("NULL", "statement_timestamp() + interval '30 days'");
    // O relógio da aplicação está ainda mais à frente: quem decide é o do banco.
    clock.advance(Duration.ofDays(31));
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreWalCycle cycle = cycle(registry);

    assertThat(cycle.run().outcome()).isEqualTo(Outcome.NOT_PENDING);
    assertThat(registry.find(KeystoreWalCycle.LAST_SUCCESS_METRIC).gauge()).isNull();
    assertThat(anomalies(registry)).isEqualTo(1);

    admin(REQUEST);
    assertThat(cycle.run().outcome()).isEqualTo(Outcome.COMPLETED);
    assertDatabaseNow(walCycleRow().succeededAt());
    assertThat(registry.get(KeystoreWalCycle.LAST_SUCCESS_METRIC).gauge().value())
        .isEqualTo((double) walCycleRow().succeededAt().getEpochSecond());
    cycle.run();
    assertThat(anomalies(registry)).as("a primeira e a da rodada que concluiu").isEqualTo(2);
  }

  // Apoio

  private static final String REQUEST =
      "UPDATE public.maintenance_run SET requests = requests + 1 WHERE task = 'wal_cycle'";
  private static final String COMPLETE =
      "UPDATE public.maintenance_run SET completions = completions + 1 WHERE task = 'wal_cycle'";

  private static double anomalies(SimpleMeterRegistry registry) {
    return registry
        .get("okei.security.control.clock.anomaly")
        .tag("control", "keystore_wal_cycle")
        .counter()
        .count();
  }

  private static long completions() throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT completions FROM maintenance_run WHERE task = 'wal_cycle'")) {
      result.next();
      return result.getLong(1);
    }
  }

  /** O instante é o do banco, gravado há pouco, e não o da aplicação, uma hora à frente. */
  private static void assertDatabaseNow(Instant at) throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery("SELECT statement_timestamp()")) {
      result.next();
      Instant now = result.getTimestamp(1).toInstant();
      assertThat(at).isBetween(now.minus(Duration.ofMinutes(2)), now);
    }
  }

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
    return cycle(registry, maintainer);
  }

  private KeystoreWalCycle cycle(SimpleMeterRegistry registry, DataSource source) {
    return new KeystoreWalCycle(
        source,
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
   * checkpoints. É o pior caso para a chave. A conexão nova que já mostra o valor prova que o
   * servidor avisou os outros processos dele, e o checkpoint pedido depois disso usa o valor novo.
   */
  private static void setMaxWalSize(int megabytes) {
    admin("ALTER SYSTEM SET min_wal_size = '" + megabytes + "MB'");
    admin("ALTER SYSTEM SET max_wal_size = '" + megabytes + "MB'");
    admin("SELECT pg_reload_conf()");
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (number("SELECT pg_size_bytes(current_setting('max_wal_size')) / 1048576") != megabytes) {
      assertThat(System.nanoTime()).as("o servidor não leu o max_wal_size").isLessThan(deadline);
      LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
    }
  }

  /** Segmentos à frente do atual que o servidor guarda, com os dois limites iguais. */
  private static long keptAhead(int maxWalMb) {
    return maxWalMb / SEGMENT_MB - 1;
  }

  private static long segmentsAhead() throws SQLException {
    String current = currentSegment();
    return walFiles().stream().filter(name -> name.compareTo(current) > 0).count();
  }

  /**
   * Gasta os segmentos à frente que passam do limite, um por troca, e confere. Com o anel no
   * limite, cada segmento que envelhece abre a vaga em que é reciclado; acima do limite não há
   * vaga, e o servidor o apaga.
   */
  private static void leaveRoomInTheRing(int maxWalMb) throws SQLException {
    advanceWal(Math.max(0, segmentsAhead() - keptAhead(maxWalMb)));
    admin("CHECKPOINT");
    assertThat(segmentsAhead()).as("segmentos à frente").isLessThanOrEqualTo(keptAhead(maxWalMb));
  }

  /** Troca de segmento tantas vezes, com um registro antes de cada uma. */
  private static void advanceWal(long segments) {
    for (long i = 0; i < segments; i++) {
      admin("SELECT pg_logical_emit_message(false, 'okei', 'advance')");
      admin("SELECT pg_switch_wal()");
    }
  }

  /** Divisa do WAL em que o segredo é posto. */
  enum Boundary {
    PAGE,
    SEGMENT;

    long from(long usable) {
      return this == PAGE
          ? WalPages.pageBoundaryFrom(usable)
          : WalPages.segmentBoundaryFrom(usable);
    }
  }

  /**
   * Grava o segredo com a divisa no meio dele: mede onde o segredo fica no registro e quanto um
   * enchimento ocupa, e enche o WAL até a posição certa. Tudo numa conexão, porque abrir outra pode
   * gravar WAL. Um registro do próprio servidor no meio tira a posição do lugar, e a medida é
   * refeita.
   */
  private static void writeAcross(Boundary boundary, byte[] secret) throws Exception {
    try (Connection admin = keystore.admin()) {
      long offset = offsetInTheRecord(admin, secret.length);
      for (int attempt = 0; attempt < 10; attempt++) {
        long start = insertPosition(admin);
        emitPadding(admin, 1024);
        long now = insertPosition(admin);
        long overhead = now - start - 1024;
        long room = overhead + 1024 + offset + secret.length;
        long target = boundary.from(now + room) - offset - secret.length / 2;
        target -= target % 8;
        emitPadding(admin, target - now - overhead);
        if (insertPosition(admin) == target) {
          emit(admin, secret);
          return;
        }
      }
    }
    throw new AssertionError("the WAL position never held still");
  }

  /** Distância, sem os cabeçalhos, do começo do registro ao segredo dentro dele. */
  private static long offsetInTheRecord(Connection admin, int size) throws Exception {
    for (int attempt = 0; attempt < 5; attempt++) {
      byte[] probe = new byte[size];
      RANDOM.nextBytes(probe);
      long before = insertPosition(admin);
      emit(admin, probe);
      for (String name : walFiles()) {
        byte[] file = walFile(name);
        for (int at = 0; at + size <= file.length; at++) {
          if (Arrays.equals(file, at, at + size, probe, 0, size)) {
            return WalPages.usable(segmentStart(admin, name) + at) - before;
          }
        }
      }
    }
    throw new AssertionError("the probe was never found whole");
  }

  private static void emit(Connection admin, byte[] content) throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement("SELECT pg_logical_emit_message(false, 'okei', ?::bytea, true)")) {
      statement.setBytes(1, content);
      statement.execute();
    }
  }

  private static void emitPadding(Connection admin, long size) throws SQLException {
    try (Statement statement = admin.createStatement()) {
      statement.execute(
          "SELECT pg_logical_emit_message(false, 'okei', repeat('x', " + size + "), true)");
    }
  }

  /** Posição do próximo registro, em bytes úteis. */
  private static long insertPosition(Connection admin) throws SQLException {
    try (Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT (pg_current_wal_insert_lsn() - '0/0'::pg_lsn)::bigint")) {
      result.next();
      return WalPages.usable(result.getLong(1));
    }
  }

  private static long segmentStart(Connection admin, String name) throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "SELECT segment_number::bigint * pg_size_bytes(current_setting('wal_segment_size'))"
                + " FROM pg_split_walfile_name(?)")) {
      statement.setString(1, name);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }

  private static long number(String sql) {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getLong(1);
    } catch (SQLException e) {
      throw new IllegalStateException("keystore admin query failed", e);
    }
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

  /** Arquivos do {@code pg_wal} que trazem o segredo, ou metade dele, cortado ou não. */
  private static List<String> walFilesContaining(byte[] secret) throws Exception {
    return walFilesMatching(file -> WalPages.contains(file, secret));
  }

  /**
   * Arquivos do {@code pg_wal} que passam na busca, copiados do contêiner um a um pelo
   * administrador do teste. Um checkpoint do servidor no meio da cópia pode dar outro nome a um
   * segmento e escondê-lo da busca: a lista só vale se é a mesma antes e depois.
   */
  private static List<String> walFilesMatching(Predicate<byte[]> search) throws Exception {
    WalPages.requireUncompressed(text("SHOW wal_compression"));
    for (int attempt = 0; attempt < 5; attempt++) {
      List<String> names = walFiles();
      List<String> found = new ArrayList<>();
      for (String name : names) {
        if (search.test(walFile(name))) {
          found.add(name);
        }
      }
      if (walFiles().equals(names)) {
        return found;
      }
    }
    throw new AssertionError("the pg_wal listing never held still");
  }

  private static byte[] walFile(String name) throws SQLException {
    return KEYSTORE.copyFileFromContainer(
        text("SHOW data_directory") + "/pg_wal/" + name, stream -> stream.readAllBytes());
  }

  private static String text(String sql) throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getString(1);
    }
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
