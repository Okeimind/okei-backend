package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeystoreAccessException;
import io.github.okeimind.privacy.Tombstone;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * {@link SignerKeyRepository} sobre o banco do keystore, com o papel {@code ks_app}. Cada leitura e
 * gravação é um comando em autocommit; a destruição abre uma transação própria e apaga só pela
 * função {@code destroy_signer_key}, porque o {@code ks_app} não tem {@code DELETE} na tabela. O
 * {@link JdbcTemplate} é próprio e não vira bean, para não tomar o lugar do banco principal.
 *
 * <p>Toda falha do JDBC sai como {@link KeystoreAccessException}, só com a operação e o SQLSTATE e
 * sem a causa: o detalhe do servidor numa violação de restrição traz a linha inteira.
 */
public final class JdbcSignerKeyRepository implements SignerKeyRepository {

  /**
   * Chaves por consulta nas duas leituras em massa. O tempo de uma consulta só cresceria com o
   * número de chaves, até passar do {@code statement_timeout} do {@code ks_app}.
   */
  static final int PAGE = 10_000;

  /**
   * Tentativas de cada página com a trava ocupada. Uma página de chaves toca todas as partições, e
   * com a rodada da reescrita em curso uma delas está sempre presa. Cada tentativa já espera o
   * {@code lock_timeout} do {@code ks_app}, e por isso não há pausa entre elas.
   */
  static final int PAGE_ATTEMPTS = 30;

  private final DataSource dataSource;
  private final JdbcTemplate jdbc;

  public JdbcSignerKeyRepository(DataSource keystore) {
    this.dataSource = keystore;
    this.jdbc = new JdbcTemplate(keystore);
  }

  @Override
  public Optional<StoredDataKey> activeDataKey() {
    return guarded(
        "read",
        () ->
            first(
                jdbc.query(
                    "SELECT version, wrapped_data_key FROM kek WHERE retired_at IS NULL"
                        + " ORDER BY version DESC LIMIT 1",
                    (row, n) -> new StoredDataKey(row.getInt(1), row.getBytes(2)))));
  }

  @Override
  public Optional<StoredDataKey> dataKey(int version) {
    return guarded(
        "read",
        () ->
            first(
                jdbc.query(
                    "SELECT version, wrapped_data_key FROM kek WHERE version = ?",
                    (row, n) -> new StoredDataKey(row.getInt(1), row.getBytes(2)),
                    version)));
  }

  @Override
  public void insertDataKeyIfAbsent(int version, byte[] wrapped, Instant createdAt) {
    guarded(
        "write",
        () ->
            jdbc.update(
                "INSERT INTO kek (version, wrapped_data_key, created_at) VALUES (?, ?, ?)"
                    + " ON CONFLICT (version) DO NOTHING",
                version,
                wrapped,
                Timestamp.from(createdAt)));
  }

  @Override
  public void insertSignerKey(StoredSignerKey key, Instant createdAt) {
    guarded(
        "write",
        () ->
            jdbc.update(
                "INSERT INTO signer_key"
                    + " (key_ref, account_id, environment, wrapped_key, kek_version, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?)",
                key.keyRef(),
                key.accountId(),
                key.environment().value(),
                key.wrapped(),
                key.kekVersion(),
                Timestamp.from(createdAt)));
  }

  @Override
  public Optional<StoredSignerKey> signerKey(UUID keyRef) {
    return guarded(
        "read",
        () ->
            first(
                jdbc.query(
                    "SELECT key_ref, account_id, environment, wrapped_key, kek_version FROM signer_key"
                        + " WHERE key_ref = ?",
                    (row, n) ->
                        new StoredSignerKey(
                            row.getObject(1, UUID.class),
                            row.getObject(2, UUID.class),
                            KeyEnvironment.fromValue(row.getString(3)),
                            row.getBytes(4),
                            row.getInt(5)),
                    keyRef)));
  }

  @Override
  public boolean destroy(Tombstone tombstone, Runnable beforeCommit) {
    return !inTransaction(List.of(tombstone), beforeCommit).isEmpty();
  }

  @Override
  public Set<UUID> destroyAll(Collection<Tombstone> tombstones) {
    return inTransaction(tombstones, () -> {});
  }

  private Set<UUID> inTransaction(Collection<Tombstone> tombstones, Runnable beforeCommit) {
    Set<UUID> removed = new LinkedHashSet<>();
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      try {
        try (PreparedStatement statement =
            connection.prepareStatement("SELECT destroy_signer_key(?, ?, ?)")) {
          for (Tombstone tombstone : tombstones) {
            statement.setObject(1, tombstone.keyRef());
            statement.setTimestamp(2, Timestamp.from(tombstone.destroyedAt()));
            statement.setString(3, tombstone.reason().value());
            try (ResultSet result = statement.executeQuery()) {
              if (result.next() && result.getBoolean(1)) {
                removed.add(tombstone.keyRef());
              }
            }
          }
        }
        beforeCommit.run();
        connection.commit();
        return removed;
      } catch (SQLException | RuntimeException e) {
        rollbackQuietly(connection);
        throw e;
      }
    } catch (SQLException e) {
      throw new KeystoreAccessException(
          "destroy", e.getSQLState() == null ? KeystoreAccessException.UNKNOWN : e.getSQLState());
    }
  }

  private static void rollbackQuietly(Connection connection) {
    try {
      connection.rollback();
    } catch (SQLException ignored) {
      // A conexão caiu; o servidor desfaz a transação aberta.
    }
  }

  @Override
  public Map<UUID, Tombstone> tombstoneLog() {
    Map<UUID, Tombstone> tombstones = new LinkedHashMap<>();
    RowMapper<Tombstone> tombstone =
        (row, n) ->
            new Tombstone(
                row.getObject(1, UUID.class),
                row.getTimestamp(2).toInstant(),
                DestructionReason.fromValue(row.getString(3)));
    List<Tombstone> page =
        page(() ->
            jdbc.query(
                "SELECT key_ref, destroyed_at, reason FROM tombstone_log"
                    + " ORDER BY key_ref LIMIT ?",
                tombstone,
                PAGE));
    while (true) {
      page.forEach(read -> tombstones.put(read.keyRef(), read));
      if (page.size() < PAGE) {
        return tombstones;
      }
      UUID last = page.getLast().keyRef();
      page =
          page(() ->
              jdbc.query(
                  "SELECT key_ref, destroyed_at, reason FROM tombstone_log"
                      + " WHERE key_ref > ? ORDER BY key_ref LIMIT ?",
                  tombstone,
                  last,
                  PAGE));
    }
  }

  @Override
  public Map<UUID, KeyEnvironment> presentKeys(Collection<UUID> keyRefs) {
    Map<UUID, KeyEnvironment> present = new LinkedHashMap<>();
    List<UUID> refs = List.copyOf(keyRefs);
    for (int from = 0; from < refs.size(); from += PAGE) {
      UUID[] page = refs.subList(from, Math.min(from + PAGE, refs.size())).toArray(UUID[]::new);
      page(() -> {
        jdbc.query(
            connection -> {
              PreparedStatement statement =
                  connection.prepareStatement(
                      "SELECT key_ref, environment FROM signer_key WHERE key_ref = ANY (?)");
              statement.setArray(1, connection.createArrayOf("uuid", page));
              return statement;
            },
            row -> {
              present.put(row.getObject(1, UUID.class), KeyEnvironment.fromValue(row.getString(2)));
            });
        return present;
      });
    }
    return present;
  }

  private static <T> T page(Supplier<T> read) {
    for (int attempt = 1; ; attempt++) {
      try {
        return guarded("read", read);
      } catch (KeystoreAccessException e) {
        if (!e.isLockNotAvailable() || attempt == PAGE_ATTEMPTS) {
          throw e;
        }
      }
    }
  }

  private static <T> T guarded(String operation, Supplier<T> action) {
    try {
      return action.get();
    } catch (DataAccessException e) {
      Throwable cause = e.getMostSpecificCause();
      String state =
          cause instanceof SQLException sql && sql.getSQLState() != null
              ? sql.getSQLState()
              : KeystoreAccessException.UNKNOWN;
      throw new KeystoreAccessException(operation, state);
    }
  }

  private static <T> Optional<T> first(List<T> rows) {
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
  }
}
