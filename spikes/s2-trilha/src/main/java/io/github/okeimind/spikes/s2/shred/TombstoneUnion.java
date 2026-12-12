package io.github.okeimind.spikes.s2.shred;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * União das lápides de três fontes, usada no runbook de restauração: {@code signer_key_tombstone}
 * do banco principal, {@code tombstone_log} do keystore e os objetos de lápide do WORM.
 *
 * <p>{@link #destroyedKeysStillInKeystore} é a verificação de invariante: nenhum {@code key_ref}
 * presente em {@code signer_key} consta em qualquer lápide. {@link #reapply} apaga de novo as
 * chaves da união que estão no keystore e completa o {@code tombstone_log}, numa transação.
 *
 * @param fromMain lápides do banco principal
 * @param fromKeystore {@code key_ref} e instante das lápides do {@code tombstone_log}
 * @param fromWorm lápides do WORM
 */
public record TombstoneUnion(
    Map<UUID, Tombstone> fromMain, Map<UUID, Instant> fromKeystore, Map<UUID, Tombstone> fromWorm) {

  public TombstoneUnion {
    fromMain = Map.copyOf(fromMain);
    fromKeystore = Map.copyOf(fromKeystore);
    fromWorm = Map.copyOf(fromWorm);
  }

  /** Lê as três fontes. */
  public static TombstoneUnion collect(Connection main, Connection keystore, WormTombstones worm)
      throws SQLException {
    return new TombstoneUnion(MainTombstones.all(main), tombstoneLog(keystore), worm.all());
  }

  /** {@code key_ref} de todas as lápides, de qualquer fonte. */
  public Set<UUID> keyRefs() {
    Set<UUID> all = new TreeSet<>(fromMain.keySet());
    all.addAll(fromKeystore.keySet());
    all.addAll(fromWorm.keySet());
    return all;
  }

  /** Instante da destruição de cada chave da união: o mais antigo entre as fontes. */
  public Map<UUID, Instant> destroyedAt() {
    Map<UUID, Instant> at = new TreeMap<>();
    fromMain.forEach((ref, t) -> at.merge(ref, t.destroyedAt(), TombstoneUnion::earliest));
    fromKeystore.forEach((ref, instant) -> at.merge(ref, instant, TombstoneUnion::earliest));
    fromWorm.forEach((ref, t) -> at.merge(ref, t.destroyedAt(), TombstoneUnion::earliest));
    return at;
  }

  /**
   * Verificação de invariante: os {@code key_ref} da união que ainda estão em {@code signer_key}. O
   * keystore está consistente com as lápides quando a lista é vazia.
   */
  public Set<UUID> destroyedKeysStillInKeystore(Connection keystore) throws SQLException {
    Set<UUID> present = new TreeSet<>();
    Set<UUID> refs = keyRefs();
    if (refs.isEmpty()) {
      return present;
    }
    try (PreparedStatement statement =
        keystore.prepareStatement("SELECT key_ref FROM signer_key WHERE key_ref = ANY (?)")) {
      Array array = keystore.createArrayOf("uuid", refs.toArray());
      statement.setArray(1, array);
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          present.add(result.getObject(1, UUID.class));
        }
      }
    }
    return present;
  }

  /**
   * Aplica a união no keystore: apaga de novo cada chave da união e grava a lápide que faltar no
   * {@code tombstone_log}, com o instante mais antigo entre as fontes, numa só transação. Devolve
   * quantas linhas de {@code signer_key} foram apagadas.
   */
  public int reapply(Connection keystore) throws SQLException {
    boolean autoCommit = keystore.getAutoCommit();
    keystore.setAutoCommit(false);
    int deleted = 0;
    try {
      for (Map.Entry<UUID, Instant> entry : destroyedAt().entrySet()) {
        deleted += KeyShredder.deleteAndLog(keystore, entry.getKey(), entry.getValue());
      }
      keystore.commit();
      return deleted;
    } catch (SQLException | RuntimeException e) {
      keystore.rollback();
      throw e;
    } finally {
      keystore.setAutoCommit(autoCommit);
    }
  }

  private static Map<UUID, Instant> tombstoneLog(Connection keystore) throws SQLException {
    Map<UUID, Instant> log = new TreeMap<>();
    try (PreparedStatement statement =
            keystore.prepareStatement("SELECT key_ref, destroyed_at FROM tombstone_log");
        ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        log.put(
            result.getObject(1, UUID.class), result.getObject(2, OffsetDateTime.class).toInstant());
      }
    }
    return log;
  }

  private static Instant earliest(Instant a, Instant b) {
    return a.isBefore(b) ? a : b;
  }
}
