package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * As leituras em massa do keystore com os prazos do {@code ks_app}: todas as lápides e todas as
 * chaves, mais de uma página, cada consulta dentro do {@code statement_timeout}. Com o volume de
 * {@code okei.keystore.load.rows}, o tempo e a memória vão para {@code target/keystore-paging.txt}.
 */
@Testcontainers
class KeystorePagingIT {

  private static final Path REPORT = Path.of("target", "keystore-paging.txt");

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  private static KeystorePostgres keystore;
  private static long rows;

  @BeforeAll
  static void load() throws Exception {
    keystore = KeystorePostgres.migrate(KEYSTORE);
    rows = KeystoreLoad.rows();
    KeystoreLoad.fill(keystore, rows);
    KeystoreLoad.fillTombstones(keystore, rows);
  }

  @Test
  void everyTombstoneIsReadWithinTheTimeoutsOfTheRole() throws Exception {
    try (HikariDataSource pool = pool()) {
      long before = usedMemory();
      long started = System.nanoTime();
      Map<UUID, Tombstone> log = new JdbcSignerKeyRepository(pool).tombstoneLog();
      double seconds = (System.nanoTime() - started) / 1e9;

      assertThat(log).hasSize(Math.toIntExact(rows));
      Files.createDirectories(REPORT.getParent());
      Files.writeString(
          REPORT,
          String.format(
              Locale.ROOT,
              "%d lápides: %.1f s, %.1f ms por página, %d MB de memória%n",
              rows,
              seconds,
              1000 * seconds / (rows / 10_000 + 1),
              (usedMemory() - before) / (1024 * 1024)));
      // O mapa inteiro precisa estar vivo na medida acima.
      assertThat(log).isNotEmpty();
    }
  }

  @Test
  void everyPresentKeyIsFoundAcrossPagesAndTheMissingOnesAreNot() throws Exception {
    List<UUID> asked = new ArrayList<>();
    KeystoreLoad.sample(keystore, 1_500).forEach(asked::addAll);
    int present = asked.size();
    assertThat(present).isGreaterThan(10_000);
    asked.add(5_000, UUID.randomUUID());
    asked.add(UUID.randomUUID());

    try (HikariDataSource pool = pool()) {
      assertThat(new JdbcSignerKeyRepository(pool).presentKeys(asked)).hasSize(present);
    }
  }

  /** A página que encontra uma partição presa espera por ela, sem falhar no prazo da trava. */
  @Test
  void pageThatMeetsALockedPartitionIsReadWhenItIsReleased() throws Exception {
    List<UUID> asked = new ArrayList<>();
    KeystoreLoad.sample(keystore, 10).forEach(asked::addAll);
    try (HikariDataSource pool = pool();
        Connection holder = keystore.admin()) {
      holder.setAutoCommit(false);
      holder
          .createStatement()
          .execute("LOCK TABLE " + KeystorePartitions.name(7) + " IN ACCESS EXCLUSIVE MODE");
      CompletableFuture<Map<UUID, KeyEnvironment>> read =
          CompletableFuture.supplyAsync(() -> new JdbcSignerKeyRepository(pool).presentKeys(asked));
      TimeUnit.MILLISECONDS.sleep(2_500);
      assertThat(read).as("mais que o prazo da trava").isNotDone();

      holder.commit();

      assertThat(read.get(10, TimeUnit.SECONDS)).hasSize(asked.size());
    }
  }

  private static HikariDataSource pool() throws Exception {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(keystore.jdbcUrl());
    config.setUsername("ks_app");
    config.setPassword(keystore.passwordOf("ks_app"));
    config.setMaximumPoolSize(1);
    return new HikariDataSource(config);
  }

  private static long usedMemory() {
    System.gc();
    Runtime runtime = Runtime.getRuntime();
    return runtime.totalMemory() - runtime.freeMemory();
  }
}
