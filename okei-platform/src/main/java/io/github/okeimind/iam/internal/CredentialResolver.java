package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.SecretHash;
import io.github.okeimind.tenancy.TenantScoped;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Cliente da função de bootstrap {@code resolve_credential}, a consulta sem contexto de tenant que
 * localiza a credencial pelo {@code key_id}. É o único lugar do código que chama a função.
 *
 * <p>Credencial revogada e {@code key_id} desconhecido voltam vazios, sem distinção.
 */
public class CredentialResolver implements TenantScoped {

  private static final String RESOLVE =
      "SELECT id, organization_id, account_id, environment, secret_sha256, scopes, expires_at,"
          + " account_status, organization_status FROM public.resolve_credential(?)";

  private final JdbcTemplate jdbc;

  public CredentialResolver(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  /** Linha da credencial com o {@code key_id}, se existir e não estiver revogada. */
  @TenantScoped.Bootstrap
  public Optional<ResolvedCredential> resolve(String keyId) {
    List<ResolvedCredential> rows = jdbc.query(RESOLVE, CredentialResolver::row, keyId);
    return rows.stream().findFirst();
  }

  private static ResolvedCredential row(ResultSet result, int rowNumber) throws SQLException {
    return new ResolvedCredential(
        result.getObject("id", UUID.class),
        result.getObject("organization_id", UUID.class),
        result.getObject("account_id", UUID.class),
        result.getString("environment"),
        SecretHash.of(result.getBytes("secret_sha256")),
        scopes(result.getArray("scopes")),
        instant(result.getTimestamp("expires_at")),
        result.getString("account_status"),
        result.getString("organization_status"));
  }

  private static List<String> scopes(Array array) throws SQLException {
    try {
      return List.of((String[]) array.getArray());
    } finally {
      array.free();
    }
  }

  private static @Nullable Instant instant(@Nullable Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toInstant();
  }
}
