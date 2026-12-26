package io.github.okeimind.privacy;

import io.github.okeimind.db.KeystorePostgres;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Carga das medições do keystore, feita pelo dono com {@code generate_series} e espalhada pelas
 * partições pelo hash. Os bytes da chave embrulhada são ruído do tamanho real.
 */
final class KeystoreLoad {

  private static final long BATCH = 1_000_000L;

  private KeystoreLoad() {}

  /** Volume de {@code okei.keystore.load.rows}; o padrão é pequeno. */
  static long rows() {
    return Long.getLong("okei.keystore.load.rows", 32_000L);
  }

  static void fill(KeystorePostgres keystore, long rows) throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("INSERT INTO kek VALUES (1, decode(repeat('00', 60), 'hex'), now(), NULL)");
      for (long done = 0; done < rows; done += BATCH) {
        statement.execute(
            "INSERT INTO signer_key SELECT gen_random_uuid(), gen_random_uuid(), 'production',"
                + " decode(md5(random()::text) || md5(random()::text) || md5(random()::text)"
                + " || substr(md5(random()::text), 1, 24), 'hex'), 1, now()"
                + " FROM generate_series(1, "
                + Math.min(BATCH, rows - done)
                + ")");
      }
      settle(statement, "signer_key");
    }
  }

  /** Lápides de chaves que não existem mais, como as de uma base antiga. */
  static void fillTombstones(KeystorePostgres keystore, long rows) throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement()) {
      for (long done = 0; done < rows; done += BATCH) {
        statement.execute(
            "INSERT INTO tombstone_log (key_ref, destroyed_at, reason)"
                + " SELECT gen_random_uuid(), now(), '"
                + DestructionReason.values()[0].value()
                + "' FROM generate_series(1, "
                + Math.min(BATCH, rows - done)
                + ")");
      }
      settle(statement, "tombstone_log");
    }
  }

  /**
   * Sem isso, o autovacuum das linhas inseridas segura as partições logo depois da carga, e a
   * reescrita perde a trava.
   */
  private static void settle(Statement statement, String table) throws SQLException {
    statement.execute("VACUUM (ANALYZE) " + table);
    statement.execute("CHECKPOINT");
  }

  /** Até {@code perPartition} chaves de cada partição, na ordem delas. */
  static List<List<UUID>> sample(KeystorePostgres keystore, int perPartition) throws SQLException {
    List<List<UUID>> keys = new ArrayList<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement()) {
      for (String partition : KeystorePartitions.NAMES) {
        List<UUID> list = new ArrayList<>();
        try (ResultSet result =
            statement.executeQuery("SELECT key_ref FROM " + partition + " LIMIT " + perPartition)) {
          while (result.next()) {
            list.add(result.getObject(1, UUID.class));
          }
        }
        keys.add(list);
      }
    }
    return keys;
  }
}
