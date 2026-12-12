package io.github.okeimind.spikes.s2;

import io.github.okeimind.spikes.s2.anchor.AnchorLeaf;
import io.github.okeimind.spikes.s2.anchor.Checkpoint;
import io.github.okeimind.spikes.s2.anchor.CheckpointStore;
import io.github.okeimind.spikes.s2.anchor.Merkle;
import io.github.okeimind.spikes.s2.anchor.RootStamper;
import io.github.okeimind.spikes.s2.anchor.TimestampTokens;
import io.github.okeimind.spikes.s2.jcs.Jcs;
import io.github.okeimind.spikes.s2.trail.AuditEvent;
import io.github.okeimind.spikes.s2.trail.AuditTrail;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * Modelo do atacante: quem tem escrita no banco. Usa a conexão do administrador, que ignora a RLS.
 *
 * <p>Isto é só o modelo do atacante. O spike não tem o gatilho contra UPDATE e DELETE nem os papéis
 * só-INSERT da tabela de eventos; com eles, o atacante continua sendo quem tem o administrador do
 * banco, e é contra ele que a âncora existe.
 *
 * <p>Os ataques "ingênuos" mexem nas linhas sem recalcular nada. A reescrita consistente recalcula
 * todos os {@code seq}, {@code prev_hash} e hashes do escopo e atualiza a cabeça, como faria quem
 * conhece o formato.
 */
public final class DatabaseAttacker {

  private final TrailDatabase db;

  public DatabaseAttacker(TrailDatabase db) {
    this.db = db;
  }

  public List<AuditEvent> read(String scope) throws SQLException {
    try (Connection admin = db.admin()) {
      return AuditTrail.readScope(admin, scope);
    }
  }

  public void deleteEvent(String scope, long seq) throws SQLException {
    update("DELETE FROM audit_event WHERE scope = ? AND seq = ?", scope, seq);
  }

  /** Troca um campo do conteúdo sem recalcular o hash. */
  public void alterData(String scope, long seq) throws SQLException {
    update(
        "UPDATE audit_event SET data = jsonb_set(data, '{geo}', '\"altered\"')"
            + " WHERE scope = ? AND seq = ?",
        scope,
        seq);
  }

  /** Insere um evento forjado na posição {@code seq}, empurrando os seguintes. */
  public void insertEvent(String scope, long seq, AuditEvent forged) throws SQLException {
    try (Connection admin = db.admin()) {
      admin.setAutoCommit(false);
      shift(admin, scope, seq, 1);
      insert(admin, scope, forged);
      admin.commit();
    }
  }

  /** Troca a posição de dois eventos. */
  public void swapEvents(String scope, long a, long b) throws SQLException {
    try (Connection admin = db.admin()) {
      admin.setAutoCommit(false);
      long parked = 1_000_000_000L;
      setSeq(admin, scope, a, parked);
      setSeq(admin, scope, b, a);
      setSeq(admin, scope, parked, b);
      admin.commit();
    }
  }

  /**
   * Reescreve o escopo de forma consistente: aplica a edição à lista de eventos, renumera a partir
   * de 1, recalcula {@code prev_hash} e hashes, regrava todos os eventos e a cabeça.
   */
  public List<AuditEvent> rewriteConsistently(String scope, UnaryOperator<List<AuditEvent>> edit)
      throws SQLException {
    List<AuditEvent> edited = edit.apply(new ArrayList<>(read(scope)));
    List<AuditEvent> rewritten = new ArrayList<>();
    String previous = null;
    long seq = 1;
    for (AuditEvent event : edited) {
      AuditEvent next =
          AuditEvent.create(scope, seq++, previous, event.type(), event.occurredAt(), event.data());
      rewritten.add(next);
      previous = next.hash();
    }
    try (Connection admin = db.admin()) {
      admin.setAutoCommit(false);
      String[] tenant = tenantOf(admin, scope);
      try (PreparedStatement delete =
          admin.prepareStatement("DELETE FROM audit_event WHERE scope = ?")) {
        delete.setString(1, scope);
        delete.executeUpdate();
      }
      for (AuditEvent event : rewritten) {
        insert(admin, scope, event, tenant);
      }
      try (PreparedStatement head =
          admin.prepareStatement(
              "UPDATE audit_chain SET last_seq = ?, last_hash = ? WHERE scope = ?")) {
        head.setLong(1, rewritten.size());
        head.setString(2, previous);
        head.setString(3, scope);
        head.executeUpdate();
      }
      admin.commit();
    }
    return rewritten;
  }

  /** Troca o hash gravado na folha de um checkpoint, sem mexer na raiz nem no carimbo. */
  public void forgeLeafHead(long checkpointId, String scope, String head) throws SQLException {
    try (Connection admin = db.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "UPDATE audit_checkpoint_leaf SET head_hash = ? WHERE checkpoint_id = ?"
                    + " AND scope = ?")) {
      statement.setString(1, head);
      statement.setLong(2, checkpointId);
      statement.setString(3, scope);
      statement.executeUpdate();
    }
  }

  /**
   * Refaz o checkpoint para a cadeia reescrita: troca a cabeça do escopo na folha, recalcula as
   * provas e a raiz. Com {@code stamper}, pede um carimbo novo da raiz e grava o {@code genTime}
   * dele; sem, mantém o carimbo original. Com {@code createdAt}, troca também o instante do
   * checkpoint.
   */
  public void forgeCheckpoint(
      long checkpointId,
      String scope,
      String head,
      @Nullable RootStamper stamper,
      @Nullable Instant createdAt)
      throws SQLException {
    try (Connection admin = db.admin()) {
      admin.setAutoCommit(false);
      Checkpoint checkpoint =
          CheckpointStore.readAll(admin).stream()
              .filter(c -> c.id() == checkpointId)
              .findFirst()
              .orElseThrow();
      List<AnchorLeaf> leaves = new ArrayList<>();
      for (Checkpoint.StoredLeaf stored : checkpoint.leaves()) {
        AnchorLeaf leaf = stored.leaf();
        leaves.add(leaf.scope().equals(scope) ? new AnchorLeaf(scope, leaf.seq(), head) : leaf);
      }
      List<byte[]> hashes = leaves.stream().map(AnchorLeaf::hash).toList();
      byte[] root = Merkle.root(hashes);
      try (PreparedStatement statement =
          admin.prepareStatement(
              "UPDATE audit_checkpoint_leaf SET head_hash = ?, proof = ? WHERE checkpoint_id = ?"
                  + " AND leaf_index = ?")) {
        for (int i = 0; i < leaves.size(); i++) {
          String[] proof =
              Merkle.inclusionProof(hashes, i).stream()
                  .map(HexFormat.of()::formatHex)
                  .toArray(String[]::new);
          statement.setString(1, leaves.get(i).headHash());
          statement.setArray(2, admin.createArrayOf("text", proof));
          statement.setLong(3, checkpointId);
          statement.setInt(4, i);
          statement.executeUpdate();
        }
      }
      try (PreparedStatement statement =
          admin.prepareStatement("UPDATE audit_checkpoint SET merkle_root = ? WHERE id = ?")) {
        statement.setString(1, HexFormat.of().formatHex(root));
        statement.setLong(2, checkpointId);
        statement.executeUpdate();
      }
      if (stamper != null) {
        byte[] token = stamper.stamp(root);
        try (PreparedStatement statement =
            admin.prepareStatement(
                "UPDATE audit_checkpoint SET tsa_token = ?, tsa_gen_time = ? WHERE id = ?")) {
          statement.setBytes(1, token);
          statement.setTimestamp(2, Timestamp.from(TimestampTokens.generationTime(token)));
          statement.setLong(3, checkpointId);
          statement.executeUpdate();
        }
      }
      if (createdAt != null) {
        try (PreparedStatement statement =
            admin.prepareStatement("UPDATE audit_checkpoint SET created_at = ? WHERE id = ?")) {
          statement.setTimestamp(1, Timestamp.from(createdAt));
          statement.setLong(2, checkpointId);
          statement.executeUpdate();
        }
      }
      admin.commit();
    }
  }

  /** Apaga um checkpoint e as folhas dele. */
  public void deleteCheckpoint(long checkpointId) throws SQLException {
    try (Connection admin = db.admin()) {
      admin.setAutoCommit(false);
      for (String sql :
          List.of(
              "DELETE FROM audit_checkpoint_leaf WHERE checkpoint_id = ?",
              "DELETE FROM audit_checkpoint WHERE id = ?")) {
        try (PreparedStatement statement = admin.prepareStatement(sql)) {
          statement.setLong(1, checkpointId);
          statement.executeUpdate();
        }
      }
      admin.commit();
    }
  }

  private void update(String sql, String scope, long seq) throws SQLException {
    try (Connection admin = db.admin();
        PreparedStatement statement = admin.prepareStatement(sql)) {
      statement.setString(1, scope);
      statement.setLong(2, seq);
      statement.executeUpdate();
    }
  }

  private static void shift(Connection admin, String scope, long fromSeq, long by)
      throws SQLException {
    long parked = 1_000_000_000L;
    try (PreparedStatement park =
            admin.prepareStatement(
                "UPDATE audit_event SET seq = seq + ? WHERE scope = ? AND seq >= ?");
        PreparedStatement back =
            admin.prepareStatement(
                "UPDATE audit_event SET seq = seq - ? WHERE scope = ? AND seq >= ?")) {
      park.setLong(1, parked + by);
      park.setString(2, scope);
      park.setLong(3, fromSeq);
      park.executeUpdate();
      back.setLong(1, parked);
      back.setString(2, scope);
      back.setLong(3, parked);
      back.executeUpdate();
    }
  }

  private static void setSeq(Connection admin, String scope, long from, long to)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement("UPDATE audit_event SET seq = ? WHERE scope = ? AND seq = ?")) {
      statement.setLong(1, to);
      statement.setString(2, scope);
      statement.setLong(3, from);
      statement.executeUpdate();
    }
  }

  private static String[] tenantOf(Connection admin, String scope) throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "SELECT organization_id::text, account_id::text, environment FROM audit_chain"
                + " WHERE scope = ?")) {
      statement.setString(1, scope);
      try (var result = statement.executeQuery()) {
        result.next();
        return new String[] {result.getString(1), result.getString(2), result.getString(3)};
      }
    }
  }

  private static void insert(Connection admin, String scope, AuditEvent event) throws SQLException {
    insert(admin, scope, event, tenantOf(admin, scope));
  }

  private static void insert(Connection admin, String scope, AuditEvent event, String[] tenant)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO audit_event (organization_id, account_id, environment, scope, seq,"
                + " prev_hash, event_type, occurred_at, data, hash)"
                + " VALUES (?::uuid, ?::uuid, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)")) {
      statement.setString(1, tenant[0]);
      statement.setString(2, tenant[1]);
      statement.setString(3, tenant[2]);
      statement.setString(4, scope);
      statement.setLong(5, event.seq());
      statement.setString(6, event.prevHash());
      statement.setString(7, event.type());
      statement.setTimestamp(8, Timestamp.from(event.occurredAt()));
      statement.setString(9, Jcs.canonicalString(event.data()));
      statement.setString(10, event.hash());
      statement.executeUpdate();
    }
  }
}
