package io.github.okeimind.spikes.s2.anchor;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/** Leitura e gravação das linhas de checkpoint, sem contexto de tenant. */
public final class CheckpointStore {

  private static final String COLUMNS =
      "id, created_at, prev_checkpoint_hash, merkle_root, leaf_count, checkpoint_hash, tsa_token,"
          + " tsa_gen_time, worm_key, worm_version_id";

  private CheckpointStore() {}

  /** Todos os checkpoints, em ordem de id, com as folhas em ordem de índice. */
  public static List<Checkpoint> readAll(Connection connection) throws SQLException {
    return read(connection, "SELECT " + COLUMNS + " FROM audit_checkpoint ORDER BY id", null);
  }

  /** O checkpoint de maior id. */
  public static Optional<Checkpoint> readLast(Connection connection) throws SQLException {
    return read(
            connection,
            "SELECT " + COLUMNS + " FROM audit_checkpoint ORDER BY id DESC LIMIT 1",
            null)
        .stream()
        .findFirst();
  }

  /** O checkpoint do id. */
  public static Optional<Checkpoint> read(Connection connection, long id) throws SQLException {
    return read(connection, "SELECT " + COLUMNS + " FROM audit_checkpoint WHERE id = ?", id)
        .stream()
        .findFirst();
  }

  /** Grava a linha do checkpoint e as folhas, na transação da conexão. */
  public static void insert(Connection connection, Checkpoint checkpoint) throws SQLException {
    try (PreparedStatement insert =
        connection.prepareStatement(
            "INSERT INTO audit_checkpoint ("
                + COLUMNS
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      insert.setLong(1, checkpoint.id());
      insert.setTimestamp(2, Timestamp.from(checkpoint.createdAt()));
      insert.setString(3, checkpoint.prevCheckpointHash());
      insert.setString(4, checkpoint.merkleRoot());
      insert.setInt(5, checkpoint.leafCount());
      insert.setString(6, checkpoint.checkpointHash());
      insert.setBytes(7, checkpoint.tsaToken());
      insert.setTimestamp(8, Timestamp.from(checkpoint.tsaGenTime()));
      insert.setString(9, checkpoint.wormKey());
      insert.setString(10, checkpoint.wormVersionId());
      insert.executeUpdate();
    }
    if (checkpoint.leaves().isEmpty()) {
      return;
    }
    try (PreparedStatement insert =
        connection.prepareStatement(
            "INSERT INTO audit_checkpoint_leaf (checkpoint_id, leaf_index, scope, seq,"
                + " head_hash, proof) VALUES (?, ?, ?, ?, ?, ?)")) {
      for (Checkpoint.StoredLeaf stored : checkpoint.leaves()) {
        Array proof = connection.createArrayOf("text", stored.proof().toArray());
        insert.setLong(1, checkpoint.id());
        insert.setInt(2, stored.index());
        insert.setString(3, stored.leaf().scope());
        insert.setLong(4, stored.leaf().seq());
        insert.setString(5, stored.leaf().headHash());
        insert.setArray(6, proof);
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  private static List<Checkpoint> read(Connection connection, String sql, @Nullable Long id)
      throws SQLException {
    List<Checkpoint> checkpoints = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      if (id != null) {
        statement.setLong(1, id);
      }
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          checkpoints.add(
              new Checkpoint(
                  result.getLong(1),
                  result.getObject(2, OffsetDateTime.class).toInstant(),
                  result.getString(3),
                  result.getString(4),
                  result.getInt(5),
                  result.getString(6),
                  result.getBytes(7),
                  result.getObject(8, OffsetDateTime.class).toInstant(),
                  List.of(),
                  result.getString(9),
                  result.getString(10)));
        }
      }
    }
    if (checkpoints.isEmpty()) {
      return checkpoints;
    }
    Map<Long, List<Checkpoint.StoredLeaf>> leaves = leaves(connection, checkpoints);
    List<Checkpoint> complete = new ArrayList<>();
    for (Checkpoint c : checkpoints) {
      complete.add(
          new Checkpoint(
              c.id(),
              c.createdAt(),
              c.prevCheckpointHash(),
              c.merkleRoot(),
              c.leafCount(),
              c.checkpointHash(),
              c.tsaToken(),
              c.tsaGenTime(),
              leaves.getOrDefault(c.id(), List.of()),
              c.wormKey(),
              c.wormVersionId()));
    }
    return complete;
  }

  private static Map<Long, List<Checkpoint.StoredLeaf>> leaves(
      Connection connection, List<Checkpoint> checkpoints) throws SQLException {
    Map<Long, List<Checkpoint.StoredLeaf>> leaves = new LinkedHashMap<>();
    Long[] ids = checkpoints.stream().map(Checkpoint::id).toArray(Long[]::new);
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT checkpoint_id, leaf_index, scope, seq, head_hash, proof"
                + " FROM audit_checkpoint_leaf WHERE checkpoint_id = ANY (?)"
                + " ORDER BY checkpoint_id, leaf_index")) {
      statement.setArray(1, connection.createArrayOf("bigint", ids));
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          String[] proof = (String[]) result.getArray(6).getArray();
          leaves
              .computeIfAbsent(result.getLong(1), key -> new ArrayList<>())
              .add(
                  new Checkpoint.StoredLeaf(
                      result.getInt(2),
                      new AnchorLeaf(result.getString(3), result.getLong(4), result.getString(5)),
                      List.of(proof)));
        }
      }
    }
    return leaves;
  }
}
