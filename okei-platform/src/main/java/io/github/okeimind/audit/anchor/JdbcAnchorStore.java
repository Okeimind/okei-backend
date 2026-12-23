package io.github.okeimind.audit.anchor;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.AnchorLeaf;
import io.github.okeimind.audit.verify.CheckpointHeader;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;

/**
 * {@link AnchorStore} sobre o banco principal, com o papel {@code app_worker} e sem contexto de
 * tenant. As tabelas da âncora não têm dado de tenant; a trilha é lida só pelas funções {@code
 * list_advanced_heads} e {@code event_hash_at}.
 *
 * <p>Cada método pega uma conexão do pool, roda numa transação curta, confirma ou desfaz e devolve
 * a conexão. Falha do banco sai como {@link AnchorStoreException} só com o SQLSTATE, sem a causa.
 */
final class JdbcAnchorStore implements AnchorStore {

  /** Teto de posições por chamada da {@code event_hash_at}. */
  static final int EVENT_HASH_BATCH = 10_000;

  private static final String HALTS =
      "SELECT h.id, h.reason, h.checkpoint_id, h.halted_at FROM public.audit_anchor_halt h"
          + " WHERE h.environment = ? AND NOT EXISTS (SELECT 1 FROM public.audit_anchor_halt_ack a"
          + " WHERE a.environment = h.environment AND a.halt_id = h.id)"
          + " ORDER BY h.halted_at, h.id";

  private static final String CHECKPOINT_COLUMNS =
      "SELECT id, created_at, leaf_count, merkle_root, prev_checkpoint_hash, checkpoint_hash,"
          + " tsa_token, tsa_gen_time, worm_key, worm_version_id FROM public.audit_checkpoint";

  private static final String LAST_CHECKPOINT =
      CHECKPOINT_COLUMNS + " WHERE environment = ? ORDER BY id DESC LIMIT 1";

  private static final String CHECKPOINT_BY_ID =
      CHECKPOINT_COLUMNS + " WHERE environment = ? AND id = ?";

  private static final String LEAVES =
      "SELECT leaf_index, scope_type, scope_id, seq, head_hash, proof"
          + " FROM public.audit_checkpoint_leaf WHERE environment = ? AND checkpoint_id = ?"
          + " ORDER BY leaf_index";

  private static final String INSERT_CHECKPOINT =
      "INSERT INTO public.audit_checkpoint (environment, id, created_at, leaf_count, merkle_root,"
          + " prev_checkpoint_hash, checkpoint_hash, tsa_token, tsa_gen_time, worm_key,"
          + " worm_version_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

  private static final String INSERT_LEAF =
      "INSERT INTO public.audit_checkpoint_leaf (environment, checkpoint_id, leaf_index,"
          + " scope_type, scope_id, seq, head_hash, proof) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";

  private static final String INSERT_HALT =
      "INSERT INTO public.audit_anchor_halt (environment, reason, checkpoint_id, halted_at)"
          + " VALUES (?, ?, ?, ?)";

  private static final String INSERT_HALT_UNLESS_PENDING =
      "INSERT INTO public.audit_anchor_halt (environment, reason, checkpoint_id, halted_at)"
          + " SELECT n.environment, n.reason, n.checkpoint_id, n.halted_at"
          + " FROM (VALUES (?::text, ?::text, ?::bigint, ?::timestamptz))"
          + " AS n (environment, reason, checkpoint_id, halted_at)"
          + " WHERE NOT EXISTS (SELECT 1 FROM public.audit_anchor_halt h"
          + " WHERE h.environment = n.environment AND h.reason = n.reason"
          + " AND h.checkpoint_id = n.checkpoint_id"
          + " AND NOT EXISTS (SELECT 1 FROM public.audit_anchor_halt_ack a"
          + " WHERE a.environment = h.environment AND a.halt_id = h.id))";

  private static final String ADVANCED_HEADS =
      "SELECT scope_type, scope_id, seq, hash FROM public.list_advanced_heads(?)";

  private static final String EVENT_HASHES =
      "SELECT ord, hash FROM public.event_hash_at(?, ?, ?, ?) ORDER BY ord";

  private static final int LEAF_BATCH = 1_000;

  private static final String IDS_AFTER =
      "SELECT id FROM public.audit_checkpoint WHERE environment = ? AND id > ? ORDER BY id"
          + " LIMIT ?";

  /** Ids lidos por consulta em {@link #checkpointIdsAfter} e {@link #ids}. */
  static final int ID_PAGE = 10_000;

  private final DataSource dataSource;

  JdbcAnchorStore(DataSource dataSource) {
    this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
  }

  /** Falha do banco, com o SQLSTATE e sem a causa. */
  static final class AnchorStoreException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    AnchorStoreException(@Nullable String sqlState) {
      super("anchor database operation failed: sqlstate=" + sqlState, null, false, false);
    }
  }

  @FunctionalInterface
  private interface Work<T> {
    T run(Connection connection) throws SQLException;
  }

  private <T> T transaction(boolean readOnly, Work<T> work) {
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      if (readOnly) {
        connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        connection.setReadOnly(true);
      }
      try {
        T result = work.run(connection);
        connection.commit();
        return result;
      } catch (SQLException | RuntimeException e) {
        connection.rollback();
        throw e;
      } finally {
        if (readOnly) {
          connection.setReadOnly(false);
          connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        }
        connection.setAutoCommit(true);
      }
    } catch (SQLException e) {
      throw new AnchorStoreException(e.getSQLState());
    }
  }

  @Override
  public State read(String environment) {
    return transaction(
        true,
        connection -> {
          List<Halt> halts = new ArrayList<>();
          try (PreparedStatement statement = connection.prepareStatement(HALTS)) {
            statement.setString(1, environment);
            try (ResultSet row = statement.executeQuery()) {
              while (row.next()) {
                halts.add(
                    new Halt(
                        row.getObject(1, UUID.class),
                        HaltReason.of(row.getString(2)),
                        row.getLong(3),
                        instant(row, 4)));
              }
            }
          }
          return new State(halts, checkpoint(connection, environment, LAST_CHECKPOINT, null));
        });
  }

  @Override
  public Optional<StoredCheckpoint> checkpoint(String environment, long id) {
    return transaction(
        true, connection -> checkpoint(connection, environment, CHECKPOINT_BY_ID, id));
  }

  @Override
  public List<Long> checkpointIdsAfter(String environment, long afterId) {
    return transaction(true, connection -> ids(connection, environment, afterId));
  }

  /**
   * Ids dos checkpoints do ambiente depois de {@code afterId}, em ordem, pela conexão de quem
   * chama, em páginas.
   */
  static List<Long> ids(Connection connection, String environment, long afterId)
      throws SQLException {
    List<Long> ids = new ArrayList<>();
    long after = afterId;
    while (true) {
      int read = 0;
      try (PreparedStatement statement = connection.prepareStatement(IDS_AFTER)) {
        statement.setString(1, environment);
        statement.setLong(2, after);
        statement.setInt(3, ID_PAGE);
        try (ResultSet row = statement.executeQuery()) {
          while (row.next()) {
            after = row.getLong(1);
            ids.add(after);
            read++;
          }
        }
      }
      if (read < ID_PAGE) {
        return ids;
      }
    }
  }

  /** O checkpoint com o id, com as folhas, pela conexão de quem chama. */
  static Optional<StoredCheckpoint> checkpoint(Connection connection, String environment, long id)
      throws SQLException {
    return checkpoint(connection, environment, CHECKPOINT_BY_ID, id);
  }

  private static Optional<StoredCheckpoint> checkpoint(
      Connection connection, String environment, String sql, @Nullable Long id)
      throws SQLException {
    StoredCheckpoint found;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, environment);
      if (id != null) {
        statement.setLong(2, id);
      }
      try (ResultSet row = statement.executeQuery()) {
        if (!row.next()) {
          return Optional.empty();
        }
        CheckpointHeader header =
            new CheckpointHeader(
                environment,
                row.getLong(1),
                instant(row, 2),
                row.getInt(3),
                row.getString(4),
                row.getString(5));
        found =
            new StoredCheckpoint(
                header,
                row.getString(6),
                row.getBytes(7),
                instant(row, 8),
                List.of(),
                row.getString(9),
                row.getString(10));
      }
    }
    List<StoredCheckpoint.StoredLeaf> leaves = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(LEAVES)) {
      statement.setString(1, environment);
      statement.setLong(2, found.id());
      try (ResultSet row = statement.executeQuery()) {
        while (row.next()) {
          Array proof = row.getArray(6);
          leaves.add(
              new StoredCheckpoint.StoredLeaf(
                  row.getInt(1),
                  new AnchorLeaf(
                      new AuditScope(
                          CheckpointObject.type(row.getString(2)), row.getObject(3, UUID.class)),
                      row.getLong(4),
                      row.getString(5)),
                  Arrays.asList((String[]) proof.getArray())));
          proof.free();
        }
      }
    }
    return Optional.of(
        new StoredCheckpoint(
            found.header(),
            found.checkpointHash(),
            found.tsaToken(),
            found.tsaGenTime(),
            leaves,
            found.wormKey(),
            found.wormVersionId()));
  }

  @Override
  public List<AnchorLeaf> advancedHeads(String environment) {
    return transaction(
        true,
        connection -> {
          List<AnchorLeaf> heads = new ArrayList<>();
          try (PreparedStatement statement = connection.prepareStatement(ADVANCED_HEADS)) {
            statement.setString(1, environment);
            try (ResultSet row = statement.executeQuery()) {
              while (row.next()) {
                heads.add(
                    new AnchorLeaf(
                        new AuditScope(
                            CheckpointObject.type(row.getString(1)), row.getObject(2, UUID.class)),
                        row.getLong(3),
                        row.getString(4)));
              }
            }
          }
          return heads;
        });
  }

  @Override
  public List<@Nullable String> eventHashes(String environment, List<AnchorLeaf> leaves) {
    return transaction(true, connection -> eventHashes(connection, environment, leaves));
  }

  private static List<@Nullable String> eventHashes(
      Connection connection, String environment, List<AnchorLeaf> leaves) throws SQLException {
    List<@Nullable String> hashes = new ArrayList<>(leaves.size());
    for (int from = 0; from < leaves.size(); from += EVENT_HASH_BATCH) {
      List<AnchorLeaf> page =
          leaves.subList(from, Math.min(leaves.size(), from + EVENT_HASH_BATCH));
      String[] types = new String[page.size()];
      UUID[] ids = new UUID[page.size()];
      Long[] seqs = new Long[page.size()];
      for (int i = 0; i < page.size(); i++) {
        types[i] = page.get(i).scope().type().value();
        ids[i] = page.get(i).scope().id();
        seqs[i] = page.get(i).seq();
      }
      try (PreparedStatement statement = connection.prepareStatement(EVENT_HASHES)) {
        statement.setString(1, environment);
        statement.setArray(2, connection.createArrayOf("text", types));
        statement.setArray(3, connection.createArrayOf("uuid", ids));
        statement.setArray(4, connection.createArrayOf("bigint", seqs));
        try (ResultSet row = statement.executeQuery()) {
          while (row.next()) {
            hashes.add(row.getString(2));
          }
        }
      }
    }
    if (hashes.size() != leaves.size()) {
      throw new IllegalStateException("event_hash_at returned a different number of rows");
    }
    return hashes;
  }

  @Override
  public void insert(String environment, StoredCheckpoint checkpoint) {
    transaction(
        false,
        connection -> {
          insert(connection, environment, checkpoint);
          return null;
        });
  }

  @Override
  public boolean restore(String environment, StoredCheckpoint checkpoint, Instant haltedAt) {
    return transaction(
        false,
        connection -> {
          insert(connection, environment, checkpoint);
          List<AnchorLeaf> leaves =
              checkpoint.leaves().stream().map(StoredCheckpoint.StoredLeaf::leaf).toList();
          List<@Nullable String> hashes = eventHashes(connection, environment, leaves);
          boolean match = true;
          for (int i = 0; i < leaves.size(); i++) {
            if (!leaves.get(i).headHash().equals(hashes.get(i))) {
              match = false;
              break;
            }
          }
          if (!match) {
            halt(
                connection,
                INSERT_HALT,
                environment,
                HaltReason.RESTORED_LEAF_MISMATCH,
                checkpoint.id(),
                haltedAt);
          }
          return match;
        });
  }

  @Override
  public void halt(String environment, HaltReason reason, long checkpointId, Instant haltedAt) {
    transaction(
        false,
        connection -> {
          halt(connection, INSERT_HALT, environment, reason, checkpointId, haltedAt);
          return null;
        });
  }

  @Override
  public void haltUnlessPending(
      String environment, HaltReason reason, long checkpointId, Instant haltedAt) {
    transaction(
        false,
        connection -> {
          halt(connection, INSERT_HALT_UNLESS_PENDING, environment, reason, checkpointId, haltedAt);
          return null;
        });
  }

  private static void halt(
      Connection connection,
      String sql,
      String environment,
      HaltReason reason,
      long checkpointId,
      Instant haltedAt)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, environment);
      statement.setString(2, reason.value());
      statement.setLong(3, checkpointId);
      statement.setTimestamp(4, Timestamp.from(haltedAt));
      statement.executeUpdate();
    }
  }

  private static void insert(Connection connection, String environment, StoredCheckpoint checkpoint)
      throws SQLException {
    CheckpointHeader header = checkpoint.header();
    try (PreparedStatement statement = connection.prepareStatement(INSERT_CHECKPOINT)) {
      statement.setString(1, environment);
      statement.setLong(2, header.id());
      statement.setTimestamp(3, Timestamp.from(header.createdAt()));
      statement.setInt(4, header.leafCount());
      statement.setString(5, header.merkleRoot());
      statement.setString(6, header.prevCheckpointHash());
      statement.setString(7, checkpoint.checkpointHash());
      statement.setBytes(8, checkpoint.tsaToken());
      statement.setTimestamp(9, Timestamp.from(checkpoint.tsaGenTime()));
      statement.setString(10, checkpoint.wormKey());
      statement.setString(11, checkpoint.wormVersionId());
      statement.executeUpdate();
    }
    try (PreparedStatement statement = connection.prepareStatement(INSERT_LEAF)) {
      int pending = 0;
      for (StoredCheckpoint.StoredLeaf stored : checkpoint.leaves()) {
        statement.setString(1, environment);
        statement.setLong(2, header.id());
        statement.setInt(3, stored.index());
        statement.setString(4, stored.leaf().scope().type().value());
        statement.setObject(5, stored.leaf().scope().id());
        statement.setLong(6, stored.leaf().seq());
        statement.setString(7, stored.leaf().headHash());
        statement.setArray(8, connection.createArrayOf("text", stored.proof().toArray()));
        statement.addBatch();
        if (++pending == LEAF_BATCH) {
          statement.executeBatch();
          pending = 0;
        }
      }
      if (pending > 0) {
        statement.executeBatch();
      }
    }
  }

  private static Instant instant(ResultSet row, int column) throws SQLException {
    return row.getObject(column, OffsetDateTime.class).toInstant();
  }
}
