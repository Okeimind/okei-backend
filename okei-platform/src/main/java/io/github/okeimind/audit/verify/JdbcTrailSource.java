package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.AuditScope;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Leitura da trilha e da âncora pela conexão de quem chama, só com {@code SELECT}, em páginas com
 * chave ({@code seq}, id, índice ou escopo), nunca com cursor que sobrevive ao commit. Toda
 * consulta filtra pelo ambiente e começa pelo índice do escopo ou do checkpoint; cada uma tem o
 * tempo máximo do {@link VerifierOptions#queryTimeout()}.
 *
 * <p>Falha do banco sai como {@link AuditVerificationException} só com o SQLSTATE, sem a causa.
 */
final class JdbcTrailSource implements TrailSource {

  private static final UUID ZERO = new UUID(0, 0);

  private static final String SCOPE_AFTER = "(scope_type, scope_id) > (?, ?)";

  private static final String EVENT_SCOPES =
      "WITH RECURSIVE s(scope_type, scope_id, n) AS ("
          + " (SELECT e.scope_type, e.scope_id, 1 FROM public.audit_event e"
          + "   WHERE e.environment = ? AND (e.scope_type, e.scope_id) > (?, ?)"
          + "   ORDER BY e.scope_type, e.scope_id LIMIT 1)"
          + " UNION ALL"
          + " SELECT x.scope_type, x.scope_id, s.n + 1 FROM s CROSS JOIN LATERAL ("
          + "   SELECT e.scope_type, e.scope_id FROM public.audit_event e"
          + "    WHERE e.environment = ? AND (e.scope_type, e.scope_id) > (s.scope_type, s.scope_id)"
          + "    ORDER BY e.scope_type, e.scope_id LIMIT 1) x"
          + " WHERE s.n < ?)"
          + " SELECT scope_type, scope_id FROM s ORDER BY n";

  private final Connection connection;
  private final int queryTimeoutSeconds;

  private JdbcTrailSource(Connection connection, VerifierOptions options) {
    this.connection = Objects.requireNonNull(connection, "connection");
    this.queryTimeoutSeconds =
        (int) Math.min(Integer.MAX_VALUE, options.queryTimeout().toSeconds());
  }

  /** Níveis de isolamento com um instantâneo só para a transação inteira. */
  private static final Set<String> SNAPSHOT_LEVELS = Set.of("repeatable read", "serializable");

  /**
   * Fonte sobre a conexão, depois de conferir no servidor que a transação é somente leitura e tem
   * um instantâneo só: autocommit desligado e isolamento {@code REPEATABLE READ} ou {@code
   * SERIALIZABLE}. Em {@code READ COMMITTED} ou em autocommit, cada consulta vê um instantâneo
   * novo, e um {@code append} ou um checkpoint gravado durante a leitura faria uma trilha íntegra
   * sair com {@code SEQ_GAP} ou {@code CHECKPOINT_MISSING}. Esta é a primeira consulta da
   * transação: é ela que fixa o instantâneo.
   *
   * @throws AuditVerificationException com {@code CONNECTION_NOT_READ_ONLY} quando a transação não
   *     é somente leitura, e com {@code CONNECTION_WITHOUT_SNAPSHOT} quando não tem instantâneo só
   */
  static JdbcTrailSource readOnly(Connection connection, VerifierOptions options) {
    JdbcTrailSource source = new JdbcTrailSource(connection, options);
    List<String> settings =
        source
            .query(
                "SELECT current_setting('transaction_read_only'),"
                    + " current_setting('transaction_isolation')",
                statement -> {},
                row -> List.of(row.getString(1), row.getString(2)))
            .stream()
            .findFirst()
            .orElse(List.of("off", ""));
    if (!"on".equals(settings.get(0))) {
      throw new AuditVerificationException(
          AuditVerificationException.Failure.CONNECTION_NOT_READ_ONLY, null);
    }
    if (source.autoCommit() || !SNAPSHOT_LEVELS.contains(settings.get(1))) {
      throw new AuditVerificationException(
          AuditVerificationException.Failure.CONNECTION_WITHOUT_SNAPSHOT, null);
    }
    return source;
  }

  private boolean autoCommit() {
    try {
      return connection.getAutoCommit();
    } catch (SQLException e) {
      throw new AuditVerificationException(
          AuditVerificationException.Failure.READ_FAILED, e.getSQLState());
    }
  }

  @Override
  public List<AuditScope> headScopes(String environment, @Nullable AuditScope after, int limit) {
    return scopes(
        "SELECT scope_type, scope_id FROM public.audit_chain WHERE environment = ? AND "
            + SCOPE_AFTER
            + " ORDER BY scope_type, scope_id LIMIT ?",
        environment,
        after,
        limit);
  }

  @Override
  public List<AuditScope> eventScopes(String environment, @Nullable AuditScope after, int limit) {
    return query(
        EVENT_SCOPES,
        statement -> {
          statement.setString(1, environment);
          statement.setString(2, after == null ? "" : after.type().value());
          statement.setObject(3, after == null ? ZERO : after.id());
          statement.setString(4, environment);
          statement.setInt(5, limit);
        },
        JdbcTrailSource::scope);
  }

  @Override
  public List<AuditScope> leafScopes(String environment, @Nullable AuditScope after, int limit) {
    return scopes(
        "SELECT DISTINCT scope_type, scope_id FROM public.audit_checkpoint_leaf"
            + " WHERE environment = ? AND "
            + SCOPE_AFTER
            + " ORDER BY scope_type, scope_id LIMIT ?",
        environment,
        after,
        limit);
  }

  @Override
  public Optional<Head> head(String environment, AuditScope scope) {
    return query(
            "SELECT last_seq, last_hash FROM public.audit_chain"
                + " WHERE environment = ? AND scope_type = ? AND scope_id = ?",
            statement -> bindScope(statement, environment, scope),
            row -> new Head(row.getLong(1), row.getString(2)))
        .stream()
        .findFirst();
  }

  @Override
  public List<Event> events(String environment, AuditScope scope, long afterSeq, int limit) {
    return query(
        "SELECT seq, organization_id, account_id, prev_hash, hash, event_type, occurred_at,"
            + " actor_type, actor_id, on_behalf_of, payload::text FROM public.audit_event"
            + " WHERE environment = ? AND scope_type = ? AND scope_id = ? AND seq > ?"
            + " ORDER BY seq LIMIT ?",
        statement -> {
          bindScope(statement, environment, scope);
          statement.setLong(4, afterSeq);
          statement.setInt(5, limit);
        },
        row ->
            new Event(
                row.getLong(1),
                row.getObject(2, UUID.class),
                row.getObject(3, UUID.class),
                row.getString(4),
                row.getString(5),
                row.getString(6),
                row.getObject(7, OffsetDateTime.class).toInstant(),
                row.getString(8),
                row.getString(9),
                row.getObject(10, UUID.class),
                row.getString(11)));
  }

  @Override
  public @Nullable String eventHash(String environment, AuditScope scope, long seq) {
    return query(
            "SELECT hash FROM public.audit_event"
                + " WHERE environment = ? AND scope_type = ? AND scope_id = ? AND seq = ?",
            statement -> {
              bindScope(statement, environment, scope);
              statement.setLong(4, seq);
            },
            row -> row.getString(1))
        .stream()
        .findFirst()
        .orElse(null);
  }

  @Override
  public List<Checkpoint> checkpoints(String environment, long afterId, int limit) {
    return query(
        "SELECT id, created_at, leaf_count, merkle_root, prev_checkpoint_hash, checkpoint_hash,"
            + " tsa_token, tsa_gen_time FROM public.audit_checkpoint"
            + " WHERE environment = ? AND id > ? ORDER BY id LIMIT ?",
        statement -> {
          statement.setString(1, environment);
          statement.setLong(2, afterId);
          statement.setInt(3, limit);
        },
        row ->
            new Checkpoint(
                row.getLong(1),
                row.getObject(2, OffsetDateTime.class).toInstant(),
                row.getInt(3),
                row.getString(4),
                row.getString(5),
                row.getString(6),
                row.getBytes(7),
                row.getObject(8, OffsetDateTime.class).toInstant()));
  }

  @Override
  public List<Leaf> checkpointLeaves(
      String environment, long checkpointId, @Nullable Leaf after, int limit) {
    return query(
        "SELECT checkpoint_id, leaf_index, scope_type, scope_id, seq, head_hash, proof"
            + " FROM public.audit_checkpoint_leaf"
            + " WHERE environment = ? AND checkpoint_id = ?"
            + " AND (leaf_index, scope_type, scope_id) > (?, ?, ?)"
            + " ORDER BY leaf_index, scope_type, scope_id LIMIT ?",
        statement -> {
          statement.setString(1, environment);
          statement.setLong(2, checkpointId);
          statement.setInt(3, after == null ? -1 : after.index());
          statement.setString(4, after == null ? "" : after.scope().type().value());
          statement.setObject(5, after == null ? ZERO : after.scope().id());
          statement.setInt(6, limit);
        },
        JdbcTrailSource::leaf);
  }

  @Override
  public List<Leaf> scopeLeaves(
      String environment, AuditScope scope, @Nullable Leaf after, int limit) {
    return query(
        "SELECT checkpoint_id, leaf_index, scope_type, scope_id, seq, head_hash, proof"
            + " FROM public.audit_checkpoint_leaf"
            + " WHERE environment = ? AND scope_type = ? AND scope_id = ?"
            + " AND (seq, checkpoint_id) > (?, ?) ORDER BY seq, checkpoint_id LIMIT ?",
        statement -> {
          bindScope(statement, environment, scope);
          statement.setLong(4, after == null ? 0 : after.seq());
          statement.setLong(5, after == null ? 0 : after.checkpointId());
          statement.setInt(6, limit);
        },
        JdbcTrailSource::leaf);
  }

  private List<AuditScope> scopes(
      String sql, String environment, @Nullable AuditScope after, int limit) {
    return query(
        sql,
        statement -> {
          statement.setString(1, environment);
          statement.setString(2, after == null ? "" : after.type().value());
          statement.setObject(3, after == null ? ZERO : after.id());
          statement.setInt(4, limit);
        },
        JdbcTrailSource::scope);
  }

  private static void bindScope(PreparedStatement statement, String environment, AuditScope scope)
      throws SQLException {
    statement.setString(1, environment);
    statement.setString(2, scope.type().value());
    statement.setObject(3, scope.id());
  }

  private static AuditScope scope(ResultSet row) throws SQLException {
    return scopeOf(row.getString(1), row.getObject(2, UUID.class));
  }

  private static Leaf leaf(ResultSet row) throws SQLException {
    Array proof = row.getArray(7);
    String[] nodes = (String[]) proof.getArray();
    proof.free();
    return new Leaf(
        row.getLong(1),
        row.getInt(2),
        scopeOf(row.getString(3), row.getObject(4, UUID.class)),
        row.getLong(5),
        row.getString(6),
        Arrays.asList(nodes));
  }

  private static AuditScope scopeOf(String type, UUID id) {
    for (AuditScope.Type candidate : AuditScope.Type.values()) {
      if (candidate.value().equals(type)) {
        return new AuditScope(candidate, id);
      }
    }
    throw new AuditVerificationException(AuditVerificationException.Failure.READ_FAILED, null);
  }

  @FunctionalInterface
  private interface Binder {
    void bind(PreparedStatement statement) throws SQLException;
  }

  @FunctionalInterface
  private interface RowMapper<T> {
    T map(ResultSet row) throws SQLException;
  }

  private <T> List<T> query(String sql, Binder binder, RowMapper<T> mapper) {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setQueryTimeout(queryTimeoutSeconds);
      binder.bind(statement);
      List<T> rows = new ArrayList<>();
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          rows.add(mapper.map(result));
        }
      }
      return rows;
    } catch (SQLException e) {
      throw new AuditVerificationException(
          AuditVerificationException.Failure.READ_FAILED, e.getSQLState());
    }
  }
}
