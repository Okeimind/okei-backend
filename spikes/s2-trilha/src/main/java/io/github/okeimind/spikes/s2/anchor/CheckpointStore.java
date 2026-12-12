package io.github.okeimind.spikes.s2.anchor;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Leitura dos checkpoints gravados, sem contexto de tenant. */
public final class CheckpointStore {

  private CheckpointStore() {}

  /** Todos os checkpoints, em ordem de id, com as folhas em ordem de índice. */
  public static List<Checkpoint> readAll(Connection connection) throws SQLException {
    Map<Long, List<Checkpoint.StoredLeaf>> leaves = new LinkedHashMap<>();
    try (PreparedStatement statement =
            connection.prepareStatement(
                "SELECT checkpoint_id, leaf_index, scope, seq, head_hash, proof"
                    + " FROM audit_checkpoint_leaf ORDER BY checkpoint_id, leaf_index");
        ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        String[] proof = (String[]) result.getArray(6).getArray();
        leaves
            .computeIfAbsent(result.getLong(1), id -> new ArrayList<>())
            .add(
                new Checkpoint.StoredLeaf(
                    result.getInt(2),
                    new AnchorLeaf(result.getString(3), result.getLong(4), result.getString(5)),
                    List.of(proof)));
      }
    }
    List<Checkpoint> checkpoints = new ArrayList<>();
    try (Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT id, created_at, merkle_root, tsa_token, tsa_gen_time, leaf_count"
                    + " FROM audit_checkpoint ORDER BY id")) {
      while (result.next()) {
        long id = result.getLong(1);
        checkpoints.add(
            new Checkpoint(
                id,
                result.getObject(2, OffsetDateTime.class).toInstant(),
                result.getString(3),
                result.getBytes(4),
                result.getObject(5, OffsetDateTime.class).toInstant(),
                result.getInt(6),
                leaves.getOrDefault(id, List.of())));
      }
    }
    return checkpoints;
  }
}
