package io.github.okeimind.spikes.s2.anchor;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Monta e grava um checkpoint: lê as cabeças que avançaram desde o último checkpoint, monta a
 * árvore de Merkle, pede o carimbo da raiz e grava o checkpoint, as folhas e as provas.
 *
 * <p>Roda com o papel {@code app_worker}, sem contexto de tenant: a leitura das cabeças passa pela
 * função {@code list_advanced_heads()}. A conexão é do checkpointer, que abre e fecha a própria
 * transação. Uma trava consultiva serializa checkpointers concorrentes. As folhas são ordenadas
 * pelo escopo ({@link String#compareTo}).
 */
public final class Checkpointer {

  /** Chave da trava consultiva do checkpoint. */
  static final long LOCK_KEY = 0x5332_414e_4348_4f52L;

  private final RootStamper stamper;
  private final Clock clock;

  public Checkpointer(RootStamper stamper, Clock clock) {
    this.stamper = Objects.requireNonNull(stamper, "stamper");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Grava um checkpoint, ou nada quando nenhuma cabeça avançou. */
  public Optional<Checkpoint> run(Connection worker) throws SQLException {
    worker.setAutoCommit(false);
    try {
      try (PreparedStatement lock = worker.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
        lock.setLong(1, LOCK_KEY);
        lock.execute();
      }
      List<AnchorLeaf> heads = advancedHeads(worker);
      if (heads.isEmpty()) {
        worker.rollback();
        return Optional.empty();
      }
      heads.sort(Comparator.comparing(AnchorLeaf::scope));
      List<byte[]> leafHashes = heads.stream().map(AnchorLeaf::hash).toList();
      byte[] root = Merkle.root(leafHashes);

      byte[] token = stamper.stamp(root);
      Instant genTime = TimestampTokens.generationTime(token);
      Instant createdAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
      long id = nextId(worker);
      String rootHex = HexFormat.of().formatHex(root);

      try (PreparedStatement insert =
          worker.prepareStatement(
              "INSERT INTO audit_checkpoint (id, created_at, leaf_count, merkle_root, tsa_token,"
                  + " tsa_gen_time) VALUES (?, ?, ?, ?, ?, ?)")) {
        insert.setLong(1, id);
        insert.setTimestamp(2, Timestamp.from(createdAt));
        insert.setInt(3, heads.size());
        insert.setString(4, rootHex);
        insert.setBytes(5, token);
        insert.setTimestamp(6, Timestamp.from(genTime));
        insert.executeUpdate();
      }
      List<Checkpoint.StoredLeaf> stored = new ArrayList<>();
      try (PreparedStatement insert =
          worker.prepareStatement(
              "INSERT INTO audit_checkpoint_leaf (checkpoint_id, leaf_index, scope, seq,"
                  + " head_hash, proof) VALUES (?, ?, ?, ?, ?, ?)")) {
        for (int index = 0; index < heads.size(); index++) {
          AnchorLeaf leaf = heads.get(index);
          List<String> proof =
              Merkle.inclusionProof(leafHashes, index).stream()
                  .map(HexFormat.of()::formatHex)
                  .toList();
          Array proofArray = worker.createArrayOf("text", proof.toArray());
          insert.setLong(1, id);
          insert.setInt(2, index);
          insert.setString(3, leaf.scope());
          insert.setLong(4, leaf.seq());
          insert.setString(5, leaf.headHash());
          insert.setArray(6, proofArray);
          insert.addBatch();
          stored.add(new Checkpoint.StoredLeaf(index, leaf, proof));
        }
        insert.executeBatch();
      }
      worker.commit();
      return Optional.of(
          new Checkpoint(id, createdAt, rootHex, token, genTime, heads.size(), stored));
    } catch (SQLException | RuntimeException e) {
      worker.rollback();
      throw e;
    }
  }

  private static List<AnchorLeaf> advancedHeads(Connection worker) throws SQLException {
    List<AnchorLeaf> heads = new ArrayList<>();
    try (Statement statement = worker.createStatement();
        ResultSet result =
            statement.executeQuery("SELECT scope, seq, hash FROM list_advanced_heads()")) {
      while (result.next()) {
        heads.add(new AnchorLeaf(result.getString(1), result.getLong(2), result.getString(3)));
      }
    }
    return heads;
  }

  private static long nextId(Connection worker) throws SQLException {
    try (Statement statement = worker.createStatement();
        ResultSet result =
            statement.executeQuery("SELECT coalesce(max(id), 0) + 1 FROM audit_checkpoint")) {
      result.next();
      return result.getLong(1);
    }
  }
}
