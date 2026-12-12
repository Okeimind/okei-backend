package io.github.okeimind.spikes.s2.shred;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Lápides em {@code signer_key_tombstone} no banco principal, gravadas pelo {@code app_worker}. */
public final class MainTombstones {

  private MainTombstones() {}

  /** Grava a lápide; se já existe, mantém a primeira. */
  public static void insert(Connection main, Tombstone tombstone) throws SQLException {
    try (PreparedStatement statement =
        main.prepareStatement(
            "INSERT INTO signer_key_tombstone (key_ref, destroyed_at, reason) VALUES (?, ?, ?)"
                + " ON CONFLICT (key_ref) DO NOTHING")) {
      statement.setObject(1, tombstone.keyRef());
      statement.setTimestamp(2, Timestamp.from(tombstone.destroyedAt()));
      statement.setString(3, tombstone.reason().code());
      statement.executeUpdate();
    }
  }

  /** Todas as lápides do banco principal, por {@code key_ref}. */
  public static Map<UUID, Tombstone> all(Connection main) throws SQLException {
    Map<UUID, Tombstone> tombstones = new LinkedHashMap<>();
    try (PreparedStatement statement =
            main.prepareStatement(
                "SELECT key_ref, destroyed_at, reason FROM signer_key_tombstone ORDER BY key_ref");
        ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        UUID keyRef = result.getObject(1, UUID.class);
        tombstones.put(
            keyRef,
            new Tombstone(
                keyRef,
                result.getObject(2, OffsetDateTime.class).toInstant(),
                Tombstone.Reason.ofCode(result.getString(3))));
      }
    }
    return tombstones;
  }
}
