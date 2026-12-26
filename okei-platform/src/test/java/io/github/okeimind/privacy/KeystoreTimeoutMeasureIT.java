package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.StatementDurations;
import io.github.okeimind.db.StatementDurations.Longest;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite;
import io.github.okeimind.privacy.internal.keys.KeystoreWalCycle;
import io.github.okeimind.privacy.internal.keys.SignerKeyRepository.StoredSignerKey;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.output.OutputFrame.OutputType;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A maior instrução de cada papel do keystore, medida no servidor, contra o {@code
 * statement_timeout} dele: a rodada da reescrita com o ciclo de WAL, pelo {@code ks_maintainer}, e
 * a leitura, a gravação, a destruição e as leituras em massa, pelo {@code ks_app}, sem reescrita em
 * curso. O volume é o de {@code okei.keystore.load.rows}, e o resultado vai para {@code
 * target/keystore-timeouts.txt}.
 */
@Testcontainers
class KeystoreTimeoutMeasureIT {

  private static final Path REPORT = Path.of("target", "keystore-timeouts.txt");

  /** Os prazos dos papéis, em milissegundos, escritos aqui e não lidos do banco. */
  private static final Map<String, Double> LIMITS =
      Map.of("ks_app", 3_000.0, "ks_maintainer", 30_000.0);

  /**
   * O que a rodada tem para terminar: a trava do agendamento, de 30 min. O {@code cron} mais
   * espaçado que a subida aceita é de 1 h, e quem cabe nela cabe nele.
   */
  private static final double LONGEST_ROUND_SECONDS = 1_800;

  private static final List<String> ROLES = List.of("ks_app", "ks_maintainer");

  private static final String SLEEP = "SELECT pg_catalog.pg_sleep(10)";

  /** O erro do corte e, quando o servidor a escreve logo abaixo, a instrução. */
  private static final Pattern CUT =
      Pattern.compile(
          "(?m)^role=(\\w+) ERROR:\\s+canceling statement due to statement timeout"
              + "(?:\\R(?:role=\\1 CONTEXT:.*\\R(?:\\t.*\\R)*)?role=\\1 STATEMENT:\\s+(.{0,80}))?");

  /** Servidor com {@code fsync}, como o do keystore; o padrão do Testcontainers o desliga. */
  @Container
  private static final PostgreSQLContainer KEYSTORE =
      KeystorePostgres.newContainer().withCommand("postgres");

  @Test
  void theLongestStatementOfEachRoleFitsItsTimeout() throws Exception {
    long rows = KeystoreLoad.rows();
    KeystorePostgres keystore = KeystorePostgres.migrate(KEYSTORE);
    KeystoreLoad.fill(keystore, rows);
    KeystoreLoad.fillTombstones(keystore, rows);
    try (Connection admin = keystore.admin()) {
      // A instrução cortada é procurada no log pelo texto do servidor, que muda com o idioma.
      try (Statement statement = admin.createStatement()) {
        statement.execute("ALTER SYSTEM SET lc_messages = 'C'");
      }
      StatementDurations.record(admin, ROLES.toArray(String[]::new));
    }

    useKeys(keystore);
    long started = System.nanoTime();
    KeystoreRewrite.Round round =
        new KeystoreRewrite(
                dataSource(keystore, "ks_maintainer"),
                Clock.systemUTC(),
                new SimpleMeterRegistry(),
                KeystoreRewrite.DEFAULT_LOCK_TIMEOUT)
            .rewriteNow();
    double seconds = (System.nanoTime() - started) / 1e9;
    for (String role : ROLES) {
      cutOnPurpose(keystore, role);
    }
    List<String> cut = awaitCutStatements();

    Map<String, Longest> longest = StatementDurations.longest(KEYSTORE);
    StringBuilder report =
        new StringBuilder(
            String.format(
                Locale.ROOT, "%d chaves; rodada com o ciclo de WAL: %.1f s%n", rows, seconds));
    longest.forEach((role, statement) ->
        report.append(
            String.format(
                Locale.ROOT,
                "%s: %.0f ms em %s%n",
                role,
                statement.millis(),
                statement.statement())));
    Files.createDirectories(REPORT.getParent());
    Files.writeString(REPORT, report);
    SoftAssertions.assertSoftly(softly -> {
      softly
          .assertThat(cut)
          .as("instruções cortadas pelo prazo, com a provocada de cada papel no fim")
          .containsExactlyElementsOf(ROLES.stream().map(role -> role + ": " + SLEEP).toList());
      softly.assertThat(round.allRewritten()).as("todas as partições reescritas").isTrue();
      softly
          .assertThat(round.walCycle().map(KeystoreWalCycle.Result::outcome))
          .as("ciclo de WAL")
          .hasValue(KeystoreWalCycle.Outcome.COMPLETED);
    });
    assertThat(seconds).as("rodada, em segundos").isLessThan(LONGEST_ROUND_SECONDS);
    assertThat(longest).containsOnlyKeys(LIMITS.keySet());
    longest.forEach((role, statement) ->
        assertThat(statement.millis())
            .as("%s em %s", role, statement.statement())
            .isLessThan(LIMITS.get(role)));
  }

  /**
   * Uma instrução que o prazo corta de propósito. Ela prova, a cada medida, que o corte aparece no
   * log; e, por ser a última, que o log já traz tudo o que veio antes.
   */
  private static void cutOnPurpose(KeystorePostgres keystore, String role) throws SQLException {
    try (Connection connection = dataSource(keystore, role).getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute("SET statement_timeout = '50ms'");
      assertThatThrownBy(() -> statement.execute(SLEEP))
          .isInstanceOfSatisfying(
              SQLException.class, failure -> assertThat(failure.getSQLState()).isEqualTo("57014"));
    }
  }

  /**
   * As instruções que o {@code statement_timeout} cortou, na ordem do log. A cortada não tem
   * duração registrada, e a reescrita e o ciclo de WAL não a lançam: sem isto, a maior instrução
   * sairia menor que o prazo justamente quando ele corta.
   */
  private static List<String> awaitCutStatements() throws InterruptedException {
    String last = ROLES.getLast() + ": " + SLEEP;
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    List<String> cut = cutStatements();
    while (!cut.contains(last) && System.nanoTime() < deadline) {
      TimeUnit.MILLISECONDS.sleep(200);
      cut = cutStatements();
    }
    return cut;
  }

  private static List<String> cutStatements() {
    return CUT.matcher(KEYSTORE.getLogs(OutputType.STDERR))
        .results()
        .map(line -> line.group(1) + ": " + line.group(2))
        .toList();
  }

  /** Numa conexão só: uma por chamada seriam milhares, e a medição contaria a abertura delas. */
  private static void useKeys(KeystorePostgres keystore) throws SQLException {
    HikariConfig config = new HikariConfig();
    config.setDataSource(dataSource(keystore, "ks_app"));
    config.setMaximumPoolSize(1);
    try (HikariDataSource pool = new HikariDataSource(config)) {
      useKeys(new JdbcSignerKeyRepository(pool), KeystoreLoad.sample(keystore, 1_000));
    }
  }

  private static void useKeys(JdbcSignerKeyRepository repository, List<List<UUID>> sample) {
    List<UUID> known = new ArrayList<>();
    sample.forEach(known::addAll);
    known.forEach(repository::signerKey);
    for (int i = 0; i < 500; i++) {
      repository.insertSignerKey(
          new StoredSignerKey(
              UUID.randomUUID(), UUID.randomUUID(), KeyEnvironment.PRODUCTION, new byte[60], 1),
          Instant.now());
      repository.destroy(
          new Tombstone(known.get(i), Instant.now(), DestructionReason.values()[0]), () -> {});
    }
    repository.presentKeys(known);
    repository.tombstoneLog();
  }

  private static PGSimpleDataSource dataSource(KeystorePostgres keystore, String role)
      throws SQLException {
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(keystore.jdbcUrl());
    dataSource.setUser(role);
    dataSource.setPassword(keystore.passwordOf(role));
    return dataSource;
  }
}
