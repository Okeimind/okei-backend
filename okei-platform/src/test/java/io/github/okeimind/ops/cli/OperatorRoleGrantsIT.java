package io.github.okeimind.ops.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.MigratedPostgres;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Ataques pelo papel real {@code app_ops}, com SQL direto: sem contexto, nada entra em {@code
 * organization}, {@code api_credential} nem {@code audit_event}, e nenhum {@code UPDATE} muda
 * linha; com o contexto {@code org} de uma organização, outra organização não entra nem muda de
 * estado; o hash das credenciais não é lido; o nome da organização não muda. Nenhum papel de
 * runtime grava em {@code organization}. Controle: o provisionamento e a desativação pela
 * ferramenta passam.
 */
@Testcontainers
class OperatorRoleGrantsIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static OpsToolHarness tool;
  private static UUID operator;
  private static UUID organization;
  private static UUID other;

  @BeforeAll
  static void provision() {
    tool = new OpsToolHarness(MigratedPostgres.migrate(POSTGRES));
    operator = tool.run("register-operator", "--bootstrap", "--name", "Ataques").id("Operador");
    organization = create("Organização atacada");
    other = create("Organização do atacante");
  }

  private static UUID create(String name) {
    return tool.run(
            "create-organization",
            "--environment",
            "production",
            "--name",
            name,
            "--operator",
            operator.toString())
        .id("Organização");
  }

  @Test
  void withoutContextNothingIsInsertedAndNoUpdateChangesARow() throws SQLException {
    try (Connection ops = tool.database().connectAs("app_ops")) {
      ops.setAutoCommit(false);
      assertDenied(
          ops,
          "INSERT INTO public.organization (id, name, created_at) VALUES ('"
              + UUID.randomUUID()
              + "', 'Intrusa', now())");
      assertDenied(ops, credentialInsert(organization));
      // O gatilho de encadeamento roda antes da política e, sem contexto, não acha a cabeça.
      assertRefused(
          ops,
          java.util.Set.of("42501", "AT003"),
          "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq, organization_id,"
              + " event_type, occurred_at, actor_type, actor_id, hash, payload) VALUES ('production',"
              + " 'organization', '"
              + organization
              + "', 99, '"
              + organization
              + "', 'organization.created', now(), 'operator', '"
              + operator
              + "', repeat('0', 64), '{}')");
      assertThat(
              update(
                  ops,
                  "UPDATE public.organization SET status = 'deactivated' WHERE id = ?",
                  organization))
          .isZero();
      ops.rollback();
    }
    assertThat(tool.rows("SELECT status FROM public.organization WHERE id = ?", organization))
        .containsExactly("active");
    assertThat(tool.count("SELECT count(*) FROM public.organization WHERE name = 'Intrusa'"))
        .isZero();
    assertThat(tool.count("SELECT count(*) FROM public.api_credential WHERE name = 'Intrusa'"))
        .isZero();
    assertThat(tool.count("SELECT count(*) FROM public.audit_event WHERE seq = 99")).isZero();
  }

  @Test
  void withTheContextOfOneOrganizationAnotherOneIsNeitherInsertedNorChanged() throws SQLException {
    try (Connection ops = tool.database().connectAs("app_ops")) {
      ops.setAutoCommit(false);
      openOrg(ops, other);
      assertDenied(
          ops,
          "INSERT INTO public.organization (id, name, created_at) VALUES ('"
              + UUID.randomUUID()
              + "', 'Outro id', now())");
      ops.rollback();
      openOrg(ops, other);
      assertThat(
              update(
                  ops,
                  "UPDATE public.organization SET status = 'deactivated' WHERE id = ?",
                  organization))
          .isZero();
      assertThat(strings(ops, "SELECT id FROM public.organization"))
          .containsExactly(other.toString());
      ops.commit();
    }
    assertThat(tool.rows("SELECT status FROM public.organization WHERE id = ?", organization))
        .containsExactly("active");
  }

  @Test
  void opsRoleReadsNoCredentialAndRenamesNoOrganization() throws SQLException {
    try (Connection ops = tool.database().connectAs("app_ops")) {
      ops.setAutoCommit(false);
      openOrg(ops, organization);
      assertDenied(ops, "SELECT secret_sha256 FROM public.api_credential");
      ops.rollback();
      openOrg(ops, organization);
      assertDenied(ops, "SELECT id FROM public.api_credential");
      ops.rollback();
      openOrg(ops, organization);
      assertDenied(
          ops,
          "UPDATE public.organization SET name = 'Renomeada' WHERE id = '" + organization + "'");
      ops.rollback();
      openOrg(ops, organization);
      assertDenied(ops, "DELETE FROM public.organization WHERE id = '" + organization + "'");
      ops.rollback();
      openOrg(ops, organization);
      assertDenied(ops, "UPDATE public.api_credential SET revoked_at = now()");
      ops.rollback();
      assertDenied(ops, "SELECT public.resolve_credential('" + "0".repeat(32) + "')");
      ops.rollback();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void runtimeRolesNeitherInsertNorUpdateOrganizations(String role) throws SQLException {
    try (Connection runtime = tool.database().connectAs(role)) {
      runtime.setAutoCommit(false);
      openOrg(runtime, organization);
      assertDenied(
          runtime,
          "INSERT INTO public.organization (id, name, created_at) VALUES ('"
              + organization
              + "', 'x', now())");
      runtime.rollback();
      openOrg(runtime, organization);
      assertDenied(
          runtime,
          "UPDATE public.organization SET status = 'deactivated' WHERE id = '"
              + organization
              + "'");
      runtime.rollback();
    }
  }

  @Test
  void controlProvisioningAndDeactivationThroughTheToolPass() {
    UUID created = create("Organização de controle");
    assertThat(
            tool.run(
                    "deactivate-organization",
                    "--organization",
                    created.toString(),
                    "--operator",
                    operator.toString())
                .exit())
        .isZero();
  }

  private static String credentialInsert(UUID organizationId) {
    return "INSERT INTO public.api_credential (id, organization_id, environment, name, key_id,"
        + " secret_sha256, scopes, created_at) VALUES ('"
        + UUID.randomUUID()
        + "', '"
        + organizationId
        + "', 'production', 'Intrusa', repeat('a', 32), decode(repeat('00', 32), 'hex'),"
        + " ARRAY['envelopes:read'], now())";
  }

  private static void openOrg(Connection connection, UUID id) throws SQLException {
    try (PreparedStatement open =
        connection.prepareStatement(
            "SELECT public.open_tenant_context('org', 'production', ?, NULL)")) {
      open.setObject(1, id);
      open.execute();
    }
  }

  private static int update(Connection connection, String sql, @Nullable Object parameter)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setObject(1, parameter);
      return statement.executeUpdate();
    }
  }

  private static java.util.List<String> strings(Connection connection, String sql)
      throws SQLException {
    java.util.List<String> values = new java.util.ArrayList<>();
    try (Statement statement = connection.createStatement();
        java.sql.ResultSet result = statement.executeQuery(sql)) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }

  /** O comando falha com {@code 42501}, a recusa de privilégio ou de política. */
  private static void assertDenied(Connection connection, String sql) throws SQLException {
    assertRefused(connection, java.util.Set.of("42501"), sql);
  }

  private static void assertRefused(Connection connection, java.util.Set<String> states, String sql)
      throws SQLException {
    try (Statement statement = connection.createStatement()) {
      assertThatThrownBy(() -> statement.execute(sql))
          .as(sql)
          .isInstanceOfSatisfying(
              SQLException.class, error -> assertThat(error.getSQLState()).isIn(states));
    }
    connection.rollback();
  }
}
