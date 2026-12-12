package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.KeyEnvironment;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@link SignerKeyRepository} sobre o banco do keystore, com o papel {@code ks_app}. Cada operação
 * é um comando em autocommit. O {@link JdbcTemplate} é próprio e não vira bean, para não tomar o
 * lugar do banco principal.
 */
public final class JdbcSignerKeyRepository implements SignerKeyRepository {

  private final JdbcTemplate jdbc;

  public JdbcSignerKeyRepository(DataSource keystore) {
    this.jdbc = new JdbcTemplate(keystore);
  }

  @Override
  public Optional<StoredDataKey> activeDataKey() {
    return first(
        jdbc.query(
            "SELECT version, wrapped_data_key FROM kek WHERE retired_at IS NULL"
                + " ORDER BY version DESC LIMIT 1",
            (row, n) -> new StoredDataKey(row.getInt(1), row.getBytes(2))));
  }

  @Override
  public Optional<StoredDataKey> dataKey(int version) {
    return first(
        jdbc.query(
            "SELECT version, wrapped_data_key FROM kek WHERE version = ?",
            (row, n) -> new StoredDataKey(row.getInt(1), row.getBytes(2)),
            version));
  }

  @Override
  public void insertDataKeyIfAbsent(int version, byte[] wrapped, Instant createdAt) {
    jdbc.update(
        "INSERT INTO kek (version, wrapped_data_key, created_at) VALUES (?, ?, ?)"
            + " ON CONFLICT (version) DO NOTHING",
        version,
        wrapped,
        Timestamp.from(createdAt));
  }

  @Override
  public void insertSignerKey(StoredSignerKey key, Instant createdAt) {
    jdbc.update(
        "INSERT INTO signer_key"
            + " (key_ref, account_id, environment, wrapped_key, kek_version, created_at)"
            + " VALUES (?, ?, ?, ?, ?, ?)",
        key.keyRef(),
        key.accountId(),
        key.environment().value(),
        key.wrapped(),
        key.kekVersion(),
        Timestamp.from(createdAt));
  }

  @Override
  public Optional<StoredSignerKey> signerKey(UUID keyRef) {
    return first(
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
            keyRef));
  }

  private static <T> Optional<T> first(List<T> rows) {
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
  }
}
