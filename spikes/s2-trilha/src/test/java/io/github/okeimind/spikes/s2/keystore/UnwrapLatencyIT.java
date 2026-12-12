package io.github.okeimind.spikes.s2.keystore;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.spikes.s2.KeystoreDatabase;
import io.github.okeimind.spikes.s2.SimulatedClock;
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
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Mede a latência de desembrulhar a chave de um signatário. Não há limite de aprovação: os números
 * vão para {@code target/s2-output/unwrap-latency.md} e para o {@code RESULTADO.md}.
 *
 * <p>Massa: 10 mil chaves num banco novo do keystore. Cada amostra é uma chamada de {@link
 * Keystore#unwrap}, medida com {@link System#nanoTime()}, por uma conexão do {@code ks_app} aberta
 * antes da medição. As 50 primeiras chamadas de cada cenário aquecem a JVM e o banco e ficam fora.
 * Percentis pelo método do posto mais próximo, como na medição do append.
 */
@TestMethodOrder(MethodOrderer.MethodName.class)
class UnwrapLatencyIT {

  private static final int KEYS = 10_000;
  private static final int SAMPLES = 500;
  private static final int WARMUP = 50;

  private static KeystoreDatabase db;
  private static InMemoryKms kms;
  private static SimulatedClock clock;
  private static List<UUID> keyRefs;
  private static final List<String> lines = new ArrayList<>();

  @BeforeAll
  static void setUp() throws SQLException {
    db = KeystoreDatabase.shared().newDatabase();
    kms = new InMemoryKms();
    clock = new SimulatedClock(Instant.parse("2026-12-12T11:00:00Z"));
    Keystore writer = new Keystore(kms, clock);
    keyRefs = new ArrayList<>(KEYS);
    try (Connection ks = db.app()) {
      writer.ensureDataKey(ks);
      ks.setAutoCommit(false);
      for (int i = 0; i < KEYS; i++) {
        keyRefs.add(writer.createSignerKey(ks, UUID.randomUUID(), "production"));
      }
      ks.commit();
    }
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("VACUUM ANALYZE signer_key");
    }
    Collections.shuffle(keyRefs, new Random(20261212L));
  }

  @AfterAll
  static void writeResults() throws IOException, SQLException {
    String version;
    long tableBytes;
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement()) {
      try (ResultSet result = statement.executeQuery("SHOW server_version")) {
        result.next();
        version = result.getString(1);
      }
      try (ResultSet result =
          statement.executeQuery("SELECT pg_total_relation_size('signer_key')")) {
        result.next();
        tableBytes = result.getLong(1);
      }
    }
    List<String> out = new ArrayList<>();
    out.add("| Cenário | Amostras | Mediana (µs) | p95 (µs) | p99 (µs) | Máximo (µs) |");
    out.add("|---|---|---|---|---|---|");
    out.addAll(lines);
    out.add("");
    out.add(
        String.format(
            Locale.ROOT,
            "Massa: %d chaves; signer_key com índices ocupa %d bytes (%.0f bytes por chave).",
            KEYS,
            tableBytes,
            (double) tableBytes / KEYS));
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
            + " (imagem postgres:18)");
    String text = String.join("\n", out) + "\n";
    System.out.println(text);
    Path dir = Path.of(System.getProperty("okei.spike.output", "target/s2-output"));
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("unwrap-latency.md"), text, StandardCharsets.UTF_8);
  }

  /** Cache frio de chave e de KEK: leitura da linha, leitura da KEK, KMS e AES-GCM. */
  @Test
  void measure1ColdKeyAndColdDataKey() throws SQLException {
    Keystore keystore = new Keystore(kms, clock);
    long[] samples = new long[SAMPLES];
    try (Connection ks = db.app()) {
      for (int i = 0; i < WARMUP + SAMPLES; i++) {
        keystore.clearCaches();
        UUID keyRef = keyRefs.get(i);
        long start = System.nanoTime();
        byte[] key = keystore.unwrap(ks, keyRef);
        long elapsed = System.nanoTime() - start;
        assertThat(key).hasSize(32);
        if (i >= WARMUP) {
          samples[i - WARMUP] = elapsed;
        }
      }
    }
    record("Cache frio da chave e da KEK (keystore, KMS e AES-GCM)", samples);
  }

  /** Cache frio de chave, KEK em cache: uma leitura no keystore e o AES-GCM. */
  @Test
  void measure2ColdKeyWarmDataKey() throws SQLException {
    Keystore keystore = new Keystore(kms, clock);
    long[] samples = new long[SAMPLES];
    int offset = WARMUP + SAMPLES;
    try (Connection ks = db.app()) {
      for (int i = 0; i < WARMUP + SAMPLES; i++) {
        UUID keyRef = keyRefs.get(offset + i);
        long start = System.nanoTime();
        byte[] key = keystore.unwrap(ks, keyRef);
        long elapsed = System.nanoTime() - start;
        assertThat(key).hasSize(32);
        if (i >= WARMUP) {
          samples[i - WARMUP] = elapsed;
        }
      }
    }
    assertThat(keystore.signerKeyReads()).isEqualTo(WARMUP + SAMPLES);
    record("Cache frio da chave, KEK em cache (keystore e AES-GCM)", samples);
  }

  /** Cache quente: a chave já desembrulhada, sem ida ao keystore. */
  @Test
  void measure3WarmKey() throws SQLException {
    Keystore keystore = new Keystore(kms, clock);
    long[] samples = new long[SAMPLES];
    List<UUID> hot = keyRefs.subList(0, 100);
    try (Connection ks = db.app()) {
      for (UUID keyRef : hot) {
        keystore.unwrap(ks, keyRef);
      }
      long readsBefore = keystore.signerKeyReads();
      for (int i = 0; i < WARMUP + SAMPLES; i++) {
        UUID keyRef = hot.get(i % hot.size());
        long start = System.nanoTime();
        byte[] key = keystore.unwrap(ks, keyRef);
        long elapsed = System.nanoTime() - start;
        assertThat(key).hasSize(32);
        if (i >= WARMUP) {
          samples[i - WARMUP] = elapsed;
        }
      }
      assertThat(keystore.signerKeyReads()).isEqualTo(readsBefore);
    }
    record("Cache quente da chave", samples);
  }

  private static void record(String scenario, long[] samples) {
    long[] sorted = samples.clone();
    Arrays.sort(sorted);
    lines.add(
        String.format(
            Locale.ROOT,
            "| %s | %d | %.1f | %.1f | %.1f | %.1f |",
            scenario,
            sorted.length,
            micros(percentile(sorted, 50)),
            micros(percentile(sorted, 95)),
            micros(percentile(sorted, 99)),
            micros(sorted[sorted.length - 1])));
  }

  /** Percentil pelo método do posto mais próximo. */
  private static long percentile(long[] sorted, int p) {
    int rank = (int) Math.ceil(p / 100.0 * sorted.length);
    return sorted[Math.max(0, rank - 1)];
  }

  private static double micros(long nanos) {
    return nanos / 1_000.0;
  }
}
