package io.github.okeimind.db;

import static io.github.okeimind.db.EnvelopeFixtures.PRODUCTION;
import static io.github.okeimind.db.EnvelopeFixtures.SANDBOX;
import static io.github.okeimind.db.EnvelopeFixtures.TABLES;
import static io.github.okeimind.db.EnvelopeFixtures.defaults;
import static io.github.okeimind.db.EnvelopeFixtures.newIds;
import static io.github.okeimind.db.EnvelopeFixtures.openContext;
import static io.github.okeimind.db.EnvelopeFixtures.strings;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.EnvelopeFixtures.Ids;
import io.github.okeimind.db.EnvelopeFixtures.RealPath;
import io.github.okeimind.db.EnvelopeFixtures.Tenant;
import io.github.okeimind.shared.UuidV7Generator;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Isolamento das sete tabelas do envelope pelos papéis reais {@code app_api} e {@code app_worker},
 * com SQL direto. A conta A (produção) tem uma linha em cada tabela, criada pelo caminho real: os
 * repositórios numa aplicação Spring conectada como {@code app_api}, dentro do {@code
 * TenantContext}. No contexto da conta B, irmã de A na mesma organização, no de uma conta de outra
 * organização e no da própria conta A em {@code sandbox}, a leitura devolve zero linhas, {@code
 * UPDATE} e {@code DELETE} afetam zero linhas e o {@code INSERT} com o trio de A é recusado pelo
 * {@code WITH CHECK}. No contexto de A em produção, as mesmas operações alcançam a linha
 * (controle).
 *
 * <p>A leitura roda pela conexão do próprio papel, com os grants dele. A escrita roda como o papel
 * por {@code SET ROLE}, numa transação desfeita do administrador que concede ao papel o privilégio
 * de tabela e desliga os gatilhos de inserção tardia: assim só a política decide, também nas
 * tabelas em que o papel não tem o grant.
 */
@Testcontainers
class EnvelopeTenantIsolationIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-12T10:00:00.123456Z"), ZoneOffset.UTC);
  private static final UuidV7Generator IDS = new UuidV7Generator(CLOCK);

  private static final UUID ORG_X = IDS.next();
  private static final UUID ORG_Y = IDS.next();
  private static final UUID ACCOUNT_A = IDS.next();
  private static final UUID ACCOUNT_B = IDS.next();
  private static final UUID ACCOUNT_C = IDS.next();
  private static final Tenant A = new Tenant(ORG_X, ACCOUNT_A, PRODUCTION);

  /** Contextos de ataque, com o eixo de cada um. */
  private static final Map<String, Tenant> ATTACKS =
      Map.of(
          "conta irmã", new Tenant(ORG_X, ACCOUNT_B, PRODUCTION),
          "outra organização", new Tenant(ORG_Y, ACCOUNT_C, PRODUCTION),
          "conta A em sandbox", new Tenant(ORG_X, ACCOUNT_A, SANDBOX));

  /** Coluna atualizada no ataque de cada tabela, sem mudar o valor. */
  private static final Map<String, String> TOUCHED_COLUMN =
      Map.of(
          "file", "status",
          "envelope", "version",
          "document", "status",
          "signer", "status",
          "signature_field", "page",
          "signing_link", "status",
          "signing_session", "expires_at");

  private static MigratedPostgres database;
  private static RealPath realPath;
  private static Ids rows;
  private static UUID location;

  @BeforeAll
  static void createRows() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    Instant now = CLOCK.instant();
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, ORG_X, "org-x", now);
      TenantFixtures.createOrganization(admin, ORG_Y, "org-y", now);
      TenantFixtures.createAccount(admin, ACCOUNT_A, ORG_X, PRODUCTION, "a", now);
      TenantFixtures.createAccount(admin, ACCOUNT_B, ORG_X, PRODUCTION, "b", now);
      TenantFixtures.createAccount(admin, ACCOUNT_C, ORG_Y, PRODUCTION, "c", now);
      location = EnvelopeFixtures.storageLocation(admin, PRODUCTION);
    }
    realPath = RealPath.start(POSTGRES, database, CLOCK);
    rows = realPath.createEnvelope(IDS, location, A, now);
  }

  @AfterAll
  static void stop() {
    if (realPath != null) {
      realPath.close();
    }
  }

  static Stream<Arguments> attacks() {
    List<Arguments> arguments = new ArrayList<>();
    for (String role : List.of("app_api", "app_worker")) {
      for (Map.Entry<String, Tenant> attack : ATTACKS.entrySet()) {
        for (String table : TABLES) {
          arguments.add(Arguments.of(role, attack.getKey(), attack.getValue(), table));
        }
      }
    }
    return arguments.stream();
  }

  @Test
  void realPathCreatedOneRowInEachTableOfAccountA() throws SQLException {
    try (Connection admin = database.admin()) {
      for (String table : TABLES) {
        assertThat(
                strings(
                    admin,
                    "SELECT organization_id || ' ' || account_id || ' ' || environment FROM"
                        + " public."
                        + table
                        + " WHERE id = ?",
                    rows.of(table)))
            .as(table)
            .containsExactly(ORG_X + " " + ACCOUNT_A + " " + PRODUCTION);
      }
    }
  }

  @ParameterizedTest(name = "{0}, {1}, {3}")
  @MethodSource("attacks")
  void otherContextsReadNothing(String role, String axis, Tenant context, String table)
      throws SQLException {
    if (!canRead(role, table)) {
      assertThat(readState(role, context, table)).isEqualTo("42501");
      return;
    }
    assertThat(readState(role, context, table)).isEqualTo("0");
  }

  @ParameterizedTest(name = "{0}, {1}, {3}")
  @MethodSource("attacks")
  void otherContextsChangeNothingAndCannotWriteTheRowsOfAccountA(
      String role, String axis, Tenant context, String table) throws SQLException {
    assertThat(writeAttempt(role, context, table)).isEqualTo(new WriteResult(0, 0, "42501 rls"));
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("controlCases")
  void contextOfAccountAInProductionReachesTheRows(String role, String table) throws SQLException {
    if (canRead(role, table)) {
      assertThat(readState(role, A, table)).isEqualTo("1");
    }
    assertThat(writeAttempt(role, A, table)).isEqualTo(new WriteResult(1, 1, "ok"));
  }

  static Stream<Arguments> controlCases() {
    List<Arguments> arguments = new ArrayList<>();
    for (String role : List.of("app_api", "app_worker")) {
      for (String table : TABLES) {
        arguments.add(Arguments.of(role, table));
      }
    }
    return arguments.stream();
  }

  // Apoio

  /** Grants de leitura da migração: o app_worker não lê signing_session. */
  private static boolean canRead(String role, String table) {
    return !(role.equals("app_worker") && table.equals("signing_session"));
  }

  /** Contagem das linhas da conta A visíveis no contexto, pela conexão do próprio papel. */
  private static String readState(String role, Tenant context, String table) throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);
      try {
        openContext(
            connection,
            "account",
            context.environment(),
            context.organizationId(),
            context.accountId());
        return strings(
                connection,
                "SELECT count(*)::text FROM public." + table + " WHERE id = ?",
                rows.of(table))
            .getFirst();
      } catch (SQLException e) {
        return e.getSQLState();
      } finally {
        connection.rollback();
      }
    }
  }

  record WriteResult(int updated, int deleted, String insert) {}

  /**
   * Como o papel, por {@code SET ROLE} numa transação desfeita do administrador: {@code UPDATE} e
   * {@code DELETE} da linha da conta A e {@code INSERT} de uma linha nova com o trio de A.
   */
  private static WriteResult writeAttempt(String role, Tenant context, String table)
      throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        // Arquivo novo da conta A para o documento novo: um arquivo vira um documento só.
        Ids spare = newIds(IDS, location);
        EnvelopeFixtures.insert(admin, "file", defaults("file", spare, A, CLOCK.instant()));
        statement.execute(
            "GRANT SELECT, INSERT, UPDATE, DELETE ON public." + table + " TO " + role);
        statement.execute("ALTER TABLE public." + table + " DISABLE TRIGGER USER");
        statement.execute("SET LOCAL ROLE " + role);
        openContext(
            admin, "account", context.environment(), context.organizationId(), context.accountId());
        String column = TOUCHED_COLUMN.get(table);
        int updated =
            EnvelopeFixtures.update(
                admin,
                "UPDATE public." + table + " SET " + column + " = " + column + " WHERE id = ?",
                rows.of(table));
        var beforeDelete = admin.setSavepoint();
        int deleted = deleteState(admin, table);
        admin.rollback(beforeDelete);
        Map<String, @Nullable Object> row =
            defaults(table, newIds(IDS, location), A, CLOCK.instant());
        reuseParents(row, table);
        if (table.equals("document")) {
          row.put("file_id", spare.file());
        }
        String insert = SchemaConstraintsIT.insertState(admin, table, row);
        if (insert.startsWith("42501")) {
          insert = "42501 rls";
        }
        return new WriteResult(updated, deleted, insert);
      } finally {
        admin.rollback();
      }
    }
  }

  private static int deleteState(Connection connection, String table) throws SQLException {
    var savepoint = connection.setSavepoint();
    try {
      return EnvelopeFixtures.update(
          connection, "DELETE FROM public." + table + " WHERE id = ?", rows.of(table));
    } catch (SQLException e) {
      // A linha visível ainda é referenciada pelas filhas: a chave recusa o DELETE.
      connection.rollback(savepoint);
      if (e.getSQLState().equals("23503")) {
        return 1;
      }
      throw e;
    }
  }

  /** A linha nova aponta para as mães da conta A, para só a política decidir. */
  private static void reuseParents(Map<String, @Nullable Object> row, String table) {
    row.computeIfPresent("envelope_id", (key, value) -> rows.envelope());
    row.computeIfPresent("document_id", (key, value) -> rows.document());
    row.computeIfPresent("signer_id", (key, value) -> rows.signer());
    row.computeIfPresent("signing_link_id", (key, value) -> rows.link());
    if (table.equals("document")) {
      row.put("position", 1);
    }
    if (table.equals("signing_link")) {
      row.put("origin", "platform_invite");
    }
  }
}
