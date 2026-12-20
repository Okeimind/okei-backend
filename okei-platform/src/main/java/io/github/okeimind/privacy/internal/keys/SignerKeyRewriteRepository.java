package io.github.okeimind.privacy.internal.keys;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;

/**
 * Estado da reescrita por resto de partição, na tabela {@code signer_key_rewrite} do keystore, com
 * o papel {@code ks_maintainer}: ele lê a tabela e atualiza só as quatro colunas de estado. As 16
 * linhas nascem na migração; o papel não insere nem apaga. Cada gravação é uma transação própria,
 * logo depois da reescrita da partição, porque o {@code VACUUM FULL} não roda em transação.
 */
public final class SignerKeyRewriteRepository {

  /** Estado de um resto. */
  public record State(
      int remainder,
      Optional<Instant> lastSuccess,
      Optional<Instant> lastAttempt,
      int consecutiveFailures,
      Optional<String> lastErrorCode) {}

  private final DataSource maintainer;
  private final Duration lockTimeout;

  public SignerKeyRewriteRepository(DataSource maintainer) {
    this(maintainer, KeystoreRewrite.DEFAULT_LOCK_TIMEOUT);
  }

  public SignerKeyRewriteRepository(DataSource maintainer, Duration lockTimeout) {
    this.maintainer = maintainer;
    this.lockTimeout = lockTimeout;
  }

  /** As linhas da tabela, por resto. */
  public Map<Integer, State> states() throws SQLException {
    Map<Integer, State> states = new TreeMap<>();
    try (Connection connection = KeystoreSessions.open(maintainer, lockTimeout);
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT partition_remainder, last_success_at, last_attempt_at,"
                    + " consecutive_failures, last_error_code FROM public.signer_key_rewrite");
        ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        int remainder = result.getInt(1);
        states.put(
            remainder,
            new State(
                remainder,
                instant(result.getTimestamp(2)),
                instant(result.getTimestamp(3)),
                result.getInt(4),
                Optional.ofNullable(result.getString(5))));
      }
    }
    return states;
  }

  /** Reescrita concluída. Devolve false quando o resto não tem linha. */
  public boolean recordSuccess(int remainder, Instant at) throws SQLException {
    return update(
        "UPDATE public.signer_key_rewrite SET last_success_at = ?, last_attempt_at = ?,"
            + " consecutive_failures = 0, last_error_code = NULL WHERE partition_remainder = ?",
        remainder,
        at,
        null);
  }

  /**
   * Reescrita que não conta: o instante da última bem-sucedida não muda. Devolve false quando o
   * resto não tem linha.
   */
  public boolean recordFailure(int remainder, Instant at, String errorCode) throws SQLException {
    return update(
        "UPDATE public.signer_key_rewrite SET last_attempt_at = ?,"
            + " consecutive_failures = consecutive_failures + 1, last_error_code = ?"
            + " WHERE partition_remainder = ?",
        remainder,
        at,
        errorCode);
  }

  private boolean update(String sql, int remainder, Instant at, @Nullable String errorCode)
      throws SQLException {
    try (Connection connection = KeystoreSessions.open(maintainer, lockTimeout);
        PreparedStatement statement = connection.prepareStatement(sql)) {
      connection.setAutoCommit(true);
      int index = 1;
      statement.setTimestamp(index++, Timestamp.from(at));
      if (errorCode == null) {
        statement.setTimestamp(index++, Timestamp.from(at));
      } else {
        statement.setString(index++, errorCode);
      }
      statement.setInt(index, remainder);
      return statement.executeUpdate() == 1;
    }
  }

  private static Optional<Instant> instant(@Nullable Timestamp timestamp) {
    return timestamp == null ? Optional.empty() : Optional.of(timestamp.toInstant());
  }

  @Override
  public String toString() {
    return "SignerKeyRewriteRepository";
  }
}
