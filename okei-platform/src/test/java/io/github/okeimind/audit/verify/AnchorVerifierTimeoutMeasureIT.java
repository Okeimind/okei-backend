package io.github.okeimind.audit.verify;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.TrailSource.Checkpoint;
import io.github.okeimind.audit.verify.TrailSource.Leaf;
import io.github.okeimind.db.MigratedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A maior consulta da verificação da trilha, com o volume de {@code okei.audit.load.events}: todos
 * os escopos e checkpoints, página por página, e uma amostra das cadeias. A trilha é gravada direto
 * nas tabelas, com um escopo grande no meio dos pequenos; a leitura não confere hash, e por isso
 * eles não precisam bater. O resultado vai para {@code target/audit-verifier-timeouts.txt}.
 */
@Testcontainers
class AnchorVerifierTimeoutMeasureIT {

  private static final Path REPORT = Path.of("target", "audit-verifier-timeouts.txt");
  private static final String ENVIRONMENT = "production";
  private static final int EVENTS_PER_SCOPE = 20;
  private static final int LEAVES_PER_CHECKPOINT = 1_000;

  /** O prazo de consulta do verificador, em milissegundos. */
  private static final double LIMIT = 60_000;

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private final Map<String, Double> longest = new TreeMap<>();

  @Test
  void theLongestQueryOfTheVerifierFitsItsTimeout() throws Exception {
    long events = Long.getLong("okei.audit.load.events", 40_000L);
    MigratedPostgres database = MigratedPostgres.migrate(POSTGRES);
    fill(database, events);

    try (Connection connection = database.admin()) {
      connection.setAutoCommit(false);
      connection.setReadOnly(true);
      connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
      VerifierOptions options = VerifierOptions.defaults();
      int page = options.pageSize();
      TrailSource source = JdbcTrailSource.readOnly(connection, options);

      List<AuditScope> heads =
          this.<AuditScope>pages(
              "cabeças", after -> source.headScopes(ENVIRONMENT, after, page), page);
      assertThat(
              this.<AuditScope>pages(
                  "escopos com evento",
                  after -> source.eventScopes(ENVIRONMENT, after, page),
                  page))
          .hasSameSizeAs(heads);
      this.<AuditScope>pages(
          "escopos com folha", after -> source.leafScopes(ENVIRONMENT, after, page), page);
      List<Checkpoint> checkpoints =
          pages(
              "checkpoints",
              after -> source.checkpoints(ENVIRONMENT, after == null ? 0 : after.id(), page),
              page);
      for (Checkpoint checkpoint : checkpoints) {
        List<Leaf> leaves =
            this.<Leaf>pages(
                "folhas do checkpoint",
                after -> source.checkpointLeaves(ENVIRONMENT, checkpoint.id(), after, page),
                page);
        assertThat(leaves).isNotEmpty();
      }
      int step = Math.max(1, heads.size() / 500);
      for (int i = 0; i < heads.size(); i += step) {
        readChain(source, heads.get(i), page);
      }
      readChain(source, largest(database), page);
      connection.rollback();
    }

    StringBuilder report = new StringBuilder(events + " eventos\n");
    longest.forEach((query, millis) ->
        report.append(String.format(Locale.ROOT, "%s: %.1f ms%n", query, millis)));
    Files.createDirectories(REPORT.getParent());
    Files.writeString(REPORT, report);
    assertThat(longest.values()).allSatisfy(millis -> assertThat(millis).isLessThan(LIMIT));
  }

  private void readChain(TrailSource source, AuditScope scope, int page) {
    timed("cabeça de um escopo", () -> source.head(ENVIRONMENT, scope));
    List<TrailSource.Event> events =
        pages(
            "eventos de um escopo",
            after -> source.events(ENVIRONMENT, scope, after == null ? 0 : after.seq(), page),
            page);
    timed("hash de um evento", () -> source.eventHash(ENVIRONMENT, scope, events.getLast().seq()));
    this.<Leaf>pages(
        "folhas de um escopo", after -> source.scopeLeaves(ENVIRONMENT, scope, after, page), page);
  }

  private <T> List<T> pages(String query, Function<@Nullable T, List<T>> read, int size) {
    List<T> all = new ArrayList<>();
    T last = null;
    while (true) {
      T after = last;
      List<T> page = timed(query, () -> read.apply(after));
      all.addAll(page);
      if (page.size() < size) {
        return all;
      }
      last = page.getLast();
    }
  }

  private <T> T timed(String query, Supplier<T> read) {
    long started = System.nanoTime();
    T result = read.get();
    longest.merge(query, (System.nanoTime() - started) / 1e6, Math::max);
    return result;
  }

  /** Metade dos eventos num escopo só, e a outra metade em cadeias de vinte. */
  private static void fill(MigratedPostgres database, long events) throws SQLException {
    long small = events / 2 / EVENTS_PER_SCOPE;
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      // Sem os gatilhos de append nem as chaves estrangeiras; as restrições de coluna valem.
      statement.execute("SET session_replication_role = replica");
      statement.execute(
          "CREATE TEMPORARY TABLE scope_load AS SELECT gen_random_uuid() AS id,"
              + " gen_random_uuid() AS org, gen_random_uuid() AS account, CASE WHEN n = 0 THEN "
              + events / 2
              + " ELSE "
              + EVENTS_PER_SCOPE
              + " END AS size, n FROM generate_series(0, "
              + small
              + ") n");
      statement.execute(
          "INSERT INTO public.audit_chain (environment, scope_type, scope_id, organization_id,"
              + " account_id, last_seq, last_hash) SELECT 'production', 'envelope', id, org,"
              + " account, size, repeat('b', 64) FROM scope_load");
      statement.execute(
          "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
              + " organization_id, account_id, prev_hash, hash, event_type, occurred_at,"
              + " actor_type, actor_id, payload) SELECT 'production', 'envelope', id, s, org,"
              + " account, CASE WHEN s > 1 THEN repeat('a', 64) END, repeat('b', 64),"
              + " 'signer.viewed', now(), 'platform', 'system', '{\"n\": 1}'"
              + " FROM scope_load CROSS JOIN LATERAL generate_series(1, size) s");
      statement.execute(
          "INSERT INTO public.audit_checkpoint (environment, id, created_at, leaf_count,"
              + " merkle_root, prev_checkpoint_hash, checkpoint_hash, tsa_token, tsa_gen_time,"
              + " worm_key, worm_version_id) SELECT 'production', c, now(), "
              + LEAVES_PER_CHECKPOINT
              + ", repeat('c', 64), CASE WHEN c > 1 THEN repeat('d', 64) END, repeat('d', 64),"
              + " '\\x00', now(), 'checkpoint/' || c, 'v1' FROM generate_series(1, "
              + (small / LEAVES_PER_CHECKPOINT + 1)
              + ") c");
      statement.execute(
          "INSERT INTO public.audit_checkpoint_leaf (environment, checkpoint_id, leaf_index,"
              + " scope_type, scope_id, seq, head_hash, proof) SELECT 'production', n / "
              + LEAVES_PER_CHECKPOINT
              + " + 1, n % "
              + LEAVES_PER_CHECKPOINT
              + ", 'envelope', id, size, repeat('b', 64),"
              + " array_fill(repeat('e', 64), ARRAY[10]) FROM scope_load");
      statement.execute("SET session_replication_role = origin");
      statement.execute(
          "VACUUM (ANALYZE) public.audit_chain, public.audit_event,"
              + " public.audit_checkpoint, public.audit_checkpoint_leaf");
    }
  }

  private static AuditScope largest(MigratedPostgres database) throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement();
        var row =
            statement.executeQuery(
                "SELECT scope_id FROM public.audit_chain ORDER BY last_seq DESC LIMIT 1")) {
      row.next();
      return AuditScope.envelope(row.getObject(1, java.util.UUID.class));
    }
  }
}
