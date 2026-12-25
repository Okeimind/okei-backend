package io.github.okeimind.db;

import static io.github.okeimind.db.EnvelopeFixtures.openAccount;
import static io.github.okeimind.db.EnvelopeFixtures.sqlState;
import static io.github.okeimind.db.EnvelopeFixtures.strings;
import static io.github.okeimind.db.EnvelopeFixtures.update;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.EnvelopeFixtures.Tenant;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Tabela {@code notification}: colunas e grants em lista fixa, a linha que nasce com o resultado do
 * envio, o destino só mascarado, o identificador do provedor sem repetição e o isolamento por
 * conta.
 */
@Testcontainers
class NotificationSchemaIT {

  private static final Instant NOW = Instant.parse("2026-03-02T12:00:00Z");
  private static final String PERMISSION_DENIED = "42501";
  private static final String CHECK = "23514";
  private static final String UNIQUE = "23505";
  private static final String FOREIGN_KEY = "23503";
  private static final String BAD_START = "NT001";

  private static final List<String> COLUMNS =
      List.of(
          "id uuid NO",
          "organization_id uuid NO",
          "account_id uuid NO",
          "environment text NO",
          "signer_id uuid NO",
          "channel text NO",
          "type text NO",
          "masked_destination text YES",
          "status text NO",
          "provider text NO",
          "provider_message_id text YES",
          "status_at timestamp with time zone NO",
          "purged_at timestamp with time zone YES");

  /** Todo privilégio de coluna dos papéis da aplicação. O que não está aqui não existe. */
  private static final List<String> GRANTS =
      List.of(
          "app_api SELECT account_id,channel,environment,id,masked_destination,organization_id,"
              + "purged_at,signer_id,status,status_at,type",
          "app_worker INSERT account_id,channel,environment,id,masked_destination,organization_id,"
              + "provider,provider_message_id,signer_id,status,status_at,type");

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final Tenant TENANT =
      new Tenant(UUID.randomUUID(), UUID.randomUUID(), "production");
  private static final Tenant SIBLING =
      new Tenant(TENANT.organizationId(), UUID.randomUUID(), "production");

  private static MigratedPostgres database;
  private static UUID signer;
  private static UUID siblingSigner;

  @BeforeAll
  static void createTenants() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, TENANT.organizationId(), "organization", NOW);
      for (Tenant tenant : List.of(TENANT, SIBLING)) {
        TenantFixtures.createAccount(
            admin,
            tenant.accountId(),
            tenant.organizationId(),
            tenant.environment(),
            "account",
            NOW);
      }
      signer = EnvelopeFixtures.signerRow(admin, TENANT, NOW);
      siblingSigner = EnvelopeFixtures.signerRow(admin, SIBLING, NOW);
    }
  }

  @Test
  void theColumnsAreTheFixedListWithoutTheDestinationOrTheCode() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT column_name || ' ' || data_type || ' ' || is_nullable"
                      + " FROM information_schema.columns WHERE table_schema = 'public'"
                      + " AND table_name = 'notification' ORDER BY ordinal_position"))
          .containsExactlyElementsOf(COLUMNS);
    }
  }

  @Test
  void theGrantsOfTheApplicationRolesAreTheFixedMatrix() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT grantee || ' ' || privilege_type || ' '"
                      + " || string_agg(column_name::text, ',' ORDER BY column_name::text)"
                      + " FROM information_schema.column_privileges"
                      + " WHERE table_schema = 'public' AND table_name = 'notification'"
                      + " AND grantee <> 'app_migrator'"
                      + " AND grantee IN (SELECT rolname FROM pg_catalog.pg_roles"
                      + " WHERE NOT rolsuper UNION SELECT 'PUBLIC')"
                      + " GROUP BY grantee, privilege_type ORDER BY 1"))
          .containsExactlyElementsOf(GRANTS);
      assertThat(
              strings(
                  admin,
                  "SELECT grantee || ' ' || privilege_type"
                      + " FROM information_schema.table_privileges"
                      + " WHERE table_schema = 'public' AND table_name = 'notification'"
                      + " AND grantee LIKE 'app\\_%' AND grantee <> 'app_migrator'"))
          .as("nenhum grant da tabela inteira")
          .isEmpty();
    }
  }

  @Test
  void theTableTheTriggerAndTheIndexesAreTheFixedDefinitions() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT pg_get_userbyid(relowner) || ' ' || relrowsecurity || ' '"
                      + " || relforcerowsecurity FROM pg_class"
                      + " WHERE oid = 'public.notification'::regclass"))
          .containsExactly("app_migrator true true");
      assertThat(
              strings(
                  admin,
                  "SELECT t.tgname || ' ' || t.tgtype || ' ' || t.tgenabled::text || ' '"
                      + " || pg_get_userbyid(p.proowner) || ' ' || p.prosecdef || ' '"
                      + " || array_to_string(p.proconfig, '|')"
                      + " FROM pg_trigger t JOIN pg_proc p ON p.oid = t.tgfoid"
                      + " WHERE t.tgrelid = 'public.notification'::regclass"
                      + " AND NOT t.tgisinternal ORDER BY 1"))
          .as("BEFORE INSERT por linha, ligado, do dono das tabelas e sem SECURITY DEFINER")
          .containsExactly(
              "notification_insert_guard 7 O app_migrator false search_path=pg_catalog, pg_temp");
      assertThat(
              strings(
                  admin,
                  "SELECT pg_get_indexdef(indexrelid) FROM pg_index"
                      + " WHERE indrelid = 'public.notification'::regclass ORDER BY 1"))
          .containsExactly(
              "CREATE INDEX notification_signer_idx ON public.notification USING btree"
                  + " (signer_id)",
              "CREATE INDEX notification_tenant_idx ON public.notification USING btree"
                  + " (organization_id, account_id)",
              "CREATE UNIQUE INDEX notification_pkey ON public.notification USING btree (id)",
              "CREATE UNIQUE INDEX notification_provider_message_key ON public.notification"
                  + " USING btree (provider, provider_message_id)"
                  + " WHERE (provider_message_id IS NOT NULL)",
              "CREATE UNIQUE INDEX notification_tenant_key ON public.notification USING btree"
                  + " (id, account_id, organization_id, environment)");
    }
  }

  @ParameterizedTest
  @CsvSource({"sent, message", "failed, message", "failed,"})
  void theWorkerInsertsTheResultOfTheSend(String status, @Nullable String message)
      throws SQLException {
    Map<String, @Nullable Object> row = row();
    row.put("status", status);
    row.put("provider_message_id", message == null ? null : message + UUID.randomUUID());

    assertThat(insertAsWorker(row)).isEqualTo("ok");
  }

  @Test
  void theRowStartsOnlyAsSentOrFailedAndNeverPurged() throws SQLException {
    assertThat(insertAsWorker(with("status", "delivered"))).isEqualTo(BAD_START);
    Map<String, @Nullable Object> purged = row();
    purged.put("masked_destination", null);
    purged.put("provider_message_id", null);
    purged.put("purged_at", NOW.atOffset(ZoneOffset.UTC));
    assertThat(insertAsAdmin(purged)).isEqualTo(BAD_START);
    assertThat(insertAsWorker(with("status", "pending"))).isEqualTo(BAD_START);
  }

  @ParameterizedTest
  @ValueSource(strings = {"someone@example.com", "+5500912345678", "a**@b", "é***@***.com", ""})
  void theDestinationIsRefusedWithoutTheMask(String destination) throws SQLException {
    assertThat(insertAsWorker(with("masked_destination", destination))).isEqualTo(CHECK);
  }

  @Test
  void theListsAreClosed() throws SQLException {
    assertThat(insertAsWorker(with("type", "invitation"))).isEqualTo(CHECK);
    assertThat(insertAsWorker(with("channel", "push"))).isEqualTo(CHECK);
    assertThat(insertAsWorker(with("provider", "Not A Name"))).isEqualTo(CHECK);
    assertThat(insertAsWorker(with("provider_message_id", null)))
        .as("aceite sem identificador")
        .isEqualTo(CHECK);
    assertThat(insertAsWorker(with("masked_destination", null))).isEqualTo(CHECK);
  }

  @Test
  void oneAcceptPerMessageOfTheProvider() throws SQLException {
    String message = "message-" + UUID.randomUUID();

    assertThat(insertAsWorker(with("provider_message_id", message))).isEqualTo("ok");
    assertThat(insertAsWorker(with("provider_message_id", message))).isEqualTo(UNIQUE);
    Map<String, @Nullable Object> otherProvider = with("provider_message_id", message);
    otherProvider.put("provider", "integration_sink");
    assertThat(insertAsWorker(otherProvider)).isEqualTo("ok");
  }

  /** O expurgo tira os dois valores juntos. Nenhum papel o faz ainda; a tabela já o exige. */
  @ParameterizedTest
  @CsvSource({
    "'purged_at = now(), masked_destination = NULL', 23514",
    "'purged_at = now(), provider_message_id = NULL', 23514",
    "'purged_at = now(), masked_destination = NULL, provider_message_id = NULL', ok"
  })
  void thePurgeRemovesTheDestinationAndTheIdOfTheProvider(String columns, String expected)
      throws SQLException {
    Map<String, @Nullable Object> row = row();
    assertThat(insertAsWorker(row)).isEqualTo("ok");

    try (Connection admin = database.admin()) {
      assertThat(
              sqlState(() ->
                  update(
                      admin,
                      "UPDATE public.notification SET " + columns + " WHERE id = ?",
                      row.get("id"))))
          .isEqualTo(expected);
    }
  }

  /** O recibo do provedor leva a linha a delivered; outro estado não entra. */
  @ParameterizedTest
  @CsvSource({"delivered, ok", "failed, ok", "pending, 23514"})
  void theStateOfTheRowAdvancesOnlyInsideTheList(String status, String expected)
      throws SQLException {
    Map<String, @Nullable Object> row = row();
    assertThat(insertAsWorker(row)).isEqualTo("ok");

    try (Connection admin = database.admin()) {
      assertThat(
              sqlState(() ->
                  update(
                      admin,
                      "UPDATE public.notification SET status = '" + status + "' WHERE id = ?",
                      row.get("id"))))
          .isEqualTo(expected);
    }
  }

  @Test
  void theSignerBelongsToTheAccountOfTheRow() throws SQLException {
    assertThat(insertAsWorker(with("signer_id", siblingSigner))).isEqualTo(FOREIGN_KEY);
    assertThat(insertAsWorker(with("account_id", SIBLING.accountId())))
        .as("política de tenant")
        .isEqualTo(PERMISSION_DENIED);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "UPDATE public.notification SET status = 'delivered'",
        "UPDATE public.notification SET masked_destination = NULL, purged_at = now()",
        "DELETE FROM public.notification",
        "SELECT id FROM public.notification"
      })
  void theWorkerOnlyInserts(String sql) throws SQLException {
    assertThat(as("app_worker", TENANT, connection -> execute(connection, sql)))
        .isEqualTo(PERMISSION_DENIED);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "SELECT provider_message_id FROM public.notification",
        "SELECT provider FROM public.notification",
        "SELECT * FROM public.notification",
        "UPDATE public.notification SET status = 'delivered'",
        "DELETE FROM public.notification"
      })
  void theApiReadsOnlyItsColumns(String sql) throws SQLException {
    assertThat(as("app_api", TENANT, connection -> execute(connection, sql)))
        .isEqualTo(PERMISSION_DENIED);
  }

  @Test
  void theApiSeesOnlyTheRowsOfTheAccount() throws SQLException {
    Map<String, @Nullable Object> row = row();
    assertThat(insertAsWorker(row)).isEqualTo("ok");
    String sql = "SELECT id::text FROM public.notification";
    List<String> own = new ArrayList<>();
    List<String> sibling = new ArrayList<>();

    assertThat(as("app_api", TENANT, connection -> own.addAll(strings(connection, sql))))
        .isEqualTo("ok");
    assertThat(as("app_api", SIBLING, connection -> sibling.addAll(strings(connection, sql))))
        .isEqualTo("ok");

    assertThat(own).contains(String.valueOf(row.get("id")));
    assertThat(sibling).isEmpty();
  }

  private static Map<String, @Nullable Object> row() {
    Map<String, @Nullable Object> row = new LinkedHashMap<>();
    row.put("id", UUID.randomUUID());
    row.put("organization_id", TENANT.organizationId());
    row.put("account_id", TENANT.accountId());
    row.put("environment", TENANT.environment());
    row.put("signer_id", signer);
    row.put("channel", "email");
    row.put("type", "otp");
    row.put("masked_destination", "a***@***.com");
    row.put("status", "sent");
    row.put("provider", "local_sink");
    row.put("provider_message_id", "message-" + UUID.randomUUID());
    OffsetDateTime statusAt = NOW.atOffset(ZoneOffset.UTC);
    row.put("status_at", statusAt);
    return row;
  }

  private static Map<String, @Nullable Object> with(String column, @Nullable Object value) {
    Map<String, @Nullable Object> row = row();
    row.put(column, value);
    return row;
  }

  private static String insertAsWorker(Map<String, @Nullable Object> row) throws SQLException {
    return as(
        "app_worker",
        TENANT,
        connection -> EnvelopeFixtures.insert(connection, "notification", row));
  }

  private static String insertAsAdmin(Map<String, @Nullable Object> row) throws SQLException {
    try (Connection admin = database.admin()) {
      return sqlState(() -> EnvelopeFixtures.insert(admin, "notification", row));
    }
  }

  private static void execute(Connection connection, String sql) throws SQLException {
    if (sql.startsWith("SELECT")) {
      strings(connection, sql);
    } else {
      update(connection, sql);
    }
  }

  private interface Work {
    void run(Connection connection) throws SQLException;
  }

  /** Roda no papel, com o contexto da conta, e devolve o SQLSTATE. */
  private static String as(String role, Tenant tenant, Work work) throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);
      openAccount(connection, tenant);
      String state = sqlState(() -> work.run(connection));
      if (state.equals("ok")) {
        connection.commit();
      } else {
        connection.rollback();
      }
      return state;
    }
  }
}
