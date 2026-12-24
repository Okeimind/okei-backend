package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.ApiKeys;
import io.github.okeimind.iam.GeneratedApiKey;
import io.github.okeimind.iam.OrganizationCredentials;
import io.github.okeimind.tenancy.TenantScoped;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@link OrganizationCredentials} sobre {@code api_credential}, no contexto de tenant da transação.
 * Grava só as colunas de criação que o grant do papel da ferramenta permite; {@code account_id} e
 * {@code expires_at} ficam nulos.
 */
public class JdbcOrganizationCredentials implements OrganizationCredentials, TenantScoped {

  private final JdbcTemplate jdbc;
  private final ApiKeys keys;

  public JdbcOrganizationCredentials(DataSource dataSource, ApiKeys keys) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.keys = Objects.requireNonNull(keys, "keys");
  }

  @Override
  public Issued issue(UUID id, UUID organizationId, String environment, Instant createdAt) {
    Objects.requireNonNull(id, "id");
    GeneratedApiKey generated = keys.generate(environment);
    jdbc.update((Connection connection) -> {
      PreparedStatement statement =
          connection.prepareStatement(
              "INSERT INTO public.api_credential (id, organization_id, environment, name,"
                  + " key_id, secret_sha256, scopes, created_at)"
                  + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)");
      statement.setObject(1, id);
      statement.setObject(2, organizationId);
      statement.setString(3, environment);
      statement.setString(4, NAME);
      statement.setString(5, generated.keyId());
      statement.setBytes(6, generated.secretHash().bytes());
      statement.setArray(7, connection.createArrayOf("text", SCOPES.toArray()));
      statement.setTimestamp(8, Timestamp.from(createdAt));
      return statement;
    });
    return new Issued(id, generated.keyId(), generated.key(), SCOPES);
  }
}
