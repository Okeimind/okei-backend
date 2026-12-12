package io.github.okeimind.spikes.s2.trail;

import static io.github.okeimind.spikes.s2.TestEvents.newEnvelopeScope;
import static io.github.okeimind.spikes.s2.TestEvents.newTenant;
import static io.github.okeimind.spikes.s2.TestEvents.signedData;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.spikes.s2.SimulatedClock;
import io.github.okeimind.spikes.s2.TrailDatabase;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Mede a latência do append. Não há limite de aprovação: os números vão para {@code
 * target/s2-output/latency.md} e para o {@code RESULTADO.md}.
 *
 * <p>Cada amostra é uma transação inteira do papel {@code app_api}: abrir o contexto de tenant,
 * acrescentar um evento e fazer o {@code COMMIT}, medida com {@link System#nanoTime()}. Os
 * escritores usam conexões próprias, abertas antes da medição, e começam cada rodada juntos numa
 * barreira. A primeira rodada de cada cenário aquece a JVM e o banco e fica fora das amostras.
 */
@TestMethodOrder(MethodOrderer.MethodName.class)
class AppendLatencyIT {

  private static final int WRITERS = 50;
  private static final int ROUNDS = 10;
  private static final int WARMUP_ROUNDS = 1;

  private static TrailDatabase db;
  private static AuditTrail trail;
  private static final List<String> lines = new ArrayList<>();

  @BeforeAll
  static void setUp() {
    db = TrailDatabase.shared();
    trail = new AuditTrail(new SimulatedClock(Instant.parse("2026-12-07T12:00:00Z")));
  }

  @AfterAll
  static void writeResults() throws IOException, SQLException {
    String version;
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery("SHOW server_version")) {
      result.next();
      version = result.getString(1);
    }
    List<String> out = new ArrayList<>();
    out.add("| Cenário | Amostras | Mediana (ms) | p95 (ms) | p99 (ms) | Máximo (ms) |");
    out.add("|---|---|---|---|---|---|");
    out.addAll(lines);
    out.add("");
    out.add(
        "JDK "
            + Runtime.version()
            + ", "
            + Runtime.getRuntime().availableProcessors()
            + " processadores, "
            + System.getProperty("os.name")
            + " "
            + System.getProperty("os.arch")
            + ", PostgreSQL "
            + version
            + " (imagem "
            + "postgres:18"
            + ")");
    String text = String.join("\n", out) + "\n";
    System.out.println(text);
    Path dir = Path.of(System.getProperty("okei.spike.output", "target/s2-output"));
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("latency.md"), text, StandardCharsets.UTF_8);
  }

  @Test
  void measuresFiftyConcurrentAppendsInTheSameScope() throws Exception {
    TenantRef tenant = newTenant();
    String scope = newEnvelopeScope();
    openScope(tenant, scope);

    long[] samples = run(WRITERS, round -> i -> scope, tenant);

    record("50 escritores, mesmo escopo", samples);
    assertThat(samples).hasSize(WRITERS * ROUNDS);
    assertThat(lastSeq(scope)).isEqualTo((long) WRITERS * (ROUNDS + WARMUP_ROUNDS));
  }

  @Test
  void measuresFiftyConcurrentAppendsWithOneScopePerAppend() throws Exception {
    TenantRef tenant = newTenant();
    int total = WRITERS * (ROUNDS + WARMUP_ROUNDS);
    String[] scopes = new String[total];
    for (int i = 0; i < total; i++) {
      scopes[i] = newEnvelopeScope();
      openScope(tenant, scopes[i]);
    }

    long[] samples = run(WRITERS, round -> i -> scopes[round * WRITERS + i], tenant);

    record("50 escritores, um escopo por apêndice", samples);
    assertThat(samples).hasSize(WRITERS * ROUNDS);
    assertThat(lastSeq(scopes[total - 1])).isEqualTo(1);
  }

  @Test
  void measuresSequentialAppendsInOneScope() throws Exception {
    TenantRef tenant = newTenant();
    String scope = newEnvelopeScope();
    openScope(tenant, scope);

    long[] samples = run("app_api", 1, round -> i -> scope, tenant, WRITERS * ROUNDS, WRITERS);

    record("1 escritor, mesmo escopo, em sequência", samples);
    assertThat(samples).hasSize(WRITERS * ROUNDS);
  }

  /**
   * Comparação: o mesmo append em sequência com o administrador, que ignora a RLS. A diferença para
   * o cenário anterior é o custo da política e do papel de runtime.
   */
  @Test
  void measuresSequentialAppendsInOneScopeWithoutRls() throws Exception {
    TenantRef tenant = newTenant();
    String scope = newEnvelopeScope();
    openScope(tenant, scope);

    long[] samples = run("admin", 1, round -> i -> scope, tenant, WRITERS * ROUNDS, WRITERS);

    record("1 escritor, mesmo escopo, em sequência, administrador sem RLS", samples);
    assertThat(samples).hasSize(WRITERS * ROUNDS);
  }

  private interface ScopeChoice {
    IndexChoice forRound(int round);
  }

  private interface IndexChoice {
    String scopeOf(int writer);
  }

  private static long[] run(int writers, ScopeChoice choice, TenantRef tenant) throws Exception {
    return run("app_api", writers, choice, tenant, ROUNDS, WARMUP_ROUNDS);
  }

  /**
   * Roda {@code warmup + rounds} rodadas; em cada uma, cada escritor faz um append. Com um escritor
   * só, {@code rounds} e {@code warmup} contam appends em sequência.
   */
  private static long[] run(
      String role, int writers, ScopeChoice choice, TenantRef tenant, int rounds, int warmup)
      throws Exception {
    List<Connection> connections = new ArrayList<>();
    try {
      for (int i = 0; i < writers; i++) {
        Connection connection = "admin".equals(role) ? db.admin() : db.connectAs(role);
        connection.setAutoCommit(false);
        connections.add(connection);
      }
      long[] samples = new long[writers * rounds];
      CyclicBarrier barrier = new CyclicBarrier(writers);
      try (ExecutorService pool = Executors.newFixedThreadPool(writers)) {
        List<Future<?>> futures = new ArrayList<>();
        for (int w = 0; w < writers; w++) {
          int writer = w;
          Connection connection = connections.get(w);
          futures.add(
              pool.submit(() -> {
                for (int round = 0; round < warmup + rounds; round++) {
                  barrier.await();
                  String scope = choice.forRound(round).scopeOf(writer);
                  long start = System.nanoTime();
                  AuditTrail.openTenantContext(connection, tenant);
                  trail.append(connection, tenant, scope, "signer.signed", signedData(round));
                  connection.commit();
                  long elapsed = System.nanoTime() - start;
                  if (round >= warmup) {
                    samples[(round - warmup) * writers + writer] = elapsed;
                  }
                }
                return null;
              }));
        }
        for (Future<?> future : futures) {
          future.get();
        }
      }
      return samples;
    } finally {
      for (Connection connection : connections) {
        connection.close();
      }
    }
  }

  private static void record(String scenario, long[] samples) {
    long[] sorted = samples.clone();
    Arrays.sort(sorted);
    lines.add(
        String.format(
            Locale.ROOT,
            "| %s | %d | %.2f | %.2f | %.2f | %.2f |",
            scenario,
            sorted.length,
            millis(percentile(sorted, 50)),
            millis(percentile(sorted, 95)),
            millis(percentile(sorted, 99)),
            millis(sorted[sorted.length - 1])));
  }

  /** Percentil pelo método do posto mais próximo. */
  private static long percentile(long[] sorted, int p) {
    int rank = (int) Math.ceil(p / 100.0 * sorted.length);
    return sorted[Math.max(0, rank - 1)];
  }

  private static double millis(long nanos) {
    return nanos / 1_000_000.0;
  }

  private static void openScope(TenantRef tenant, String scope) throws SQLException {
    try (Connection connection = db.apiTransaction(tenant)) {
      trail.openScope(connection, tenant, scope);
      connection.commit();
    }
  }

  private static long lastSeq(String scope) throws SQLException {
    try (Connection admin = db.admin();
        var statement =
            admin.prepareStatement("SELECT last_seq FROM audit_chain WHERE scope = ?")) {
      statement.setString(1, scope);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }
}
