package io.github.okeimind.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * Organizações e contas de teste, gravadas pelo administrador do banco, que ignora a RLS. Nenhum
 * papel de runtime grava nessas tabelas; a criação real vem pelas rotas de conta e pela ferramenta
 * de operação.
 */
public final class TenantFixtures {

  /** Retenções das contas de teste. O banco não tem valor padrão para elas. */
  public static final int DOCUMENT_RETENTION_YEARS = 5;

  public static final int IMAGE_RETENTION_DAYS = 90;

  private TenantFixtures() {}

  public static void createOrganization(Connection admin, UUID id, String name, Instant createdAt)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.organization (id, name, created_at) VALUES (?, ?, ?)")) {
      statement.setObject(1, id);
      statement.setString(2, name);
      statement.setTimestamp(3, Timestamp.from(createdAt));
      statement.executeUpdate();
    }
  }

  public static void createAccount(
      Connection admin,
      UUID id,
      UUID organizationId,
      String environment,
      String name,
      Instant createdAt)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.account (id, organization_id, environment, name,"
                + " document_retention_years, image_retention_days, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)")) {
      statement.setObject(1, id);
      statement.setObject(2, organizationId);
      statement.setString(3, environment);
      statement.setString(4, name);
      statement.setInt(5, DOCUMENT_RETENTION_YEARS);
      statement.setInt(6, IMAGE_RETENTION_DAYS);
      statement.setTimestamp(7, Timestamp.from(createdAt));
      statement.executeUpdate();
    }
  }
}
