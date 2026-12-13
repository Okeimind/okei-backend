package io.github.okeimind.db;

import static io.github.okeimind.db.EnvelopeFixtures.PRODUCTION;
import static io.github.okeimind.db.EnvelopeFixtures.TABLES;
import static io.github.okeimind.db.EnvelopeFixtures.defaults;
import static io.github.okeimind.db.EnvelopeFixtures.insertAll;
import static io.github.okeimind.db.EnvelopeFixtures.newIds;
import static io.github.okeimind.db.EnvelopeFixtures.openAccount;
import static io.github.okeimind.db.EnvelopeFixtures.strings;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.EnvelopeFixtures.Ids;
import io.github.okeimind.db.EnvelopeFixtures.Tenant;
import io.github.okeimind.shared.UuidV7Generator;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Grants por coluna e imutabilidade do conteúdo do envelope, contra os papéis reais {@code
 * app_api}, {@code app_worker} e {@code app_seal} com SQL direto no contexto da conta.
 *
 * <p>A matriz de privilégios dos quatro papéis de runtime nas sete tabelas é fixa aqui. O que a
 * matriz nega é recusado com {@code 42501}; o que ela concede e os gatilhos limitam é recusado com
 * {@code EN003}: contato do signatário fora de {@code pending} e {@code viewed}, arquivo que saiu
 * de {@code awaiting_upload} e documento, signatário ou campo inserido depois da transação que
 * criou o envelope.
 */
@Testcontainers
class EnvelopeImmutabilityIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");
  private static final UuidV7Generator IDS = new UuidV7Generator(Clock.fixed(NOW, ZoneOffset.UTC));
  private static final UUID ORG = IDS.next();
  private static final UUID ACCOUNT = IDS.next();
  private static final Tenant TENANT = new Tenant(ORG, ACCOUNT, PRODUCTION);

  private static final List<String> ROLES =
      List.of("app_api", "app_seal", "app_validator", "app_worker");

  // Colunas de cada tabela, na ordem do catálogo. Listas fixas.
  private static final String FILE_ALL =
      "id,organization_id,account_id,environment,storage_location_id,storage_key,"
          + "declared_size_bytes,size_bytes,sha256,pages,status,rejection_code,created_at,"
          + "expires_at";
  private static final String ENVELOPE_ALL =
      "id,organization_id,account_id,environment,external_reference,signing_order,deadline_at,"
          + "allows_refusal,otp_moment,status,created_at,status_changed_at,concluding_at,"
          + "concluded_at,refused_at,expired_at,canceled_at,cancel_reason,retention_until,"
          + "image_retention_until,purged_at,version,created_xact";
  private static final String DOCUMENT_ALL =
      "id,envelope_id,organization_id,account_id,environment,position,name,file_id,"
          + "sha256_original,sha256_pre_seal,sha256_sealed_revision,dtbs_sha256,sha256_final,"
          + "storage_key_original,storage_key_pre_seal,storage_key_final,status";
  private static final String SIGNER_ALL =
      "id,envelope_id,organization_id,account_id,environment,external_reference,role,"
          + "signing_position,status,required_evidence,otp_required,notifications,key_ref,"
          + "name_enc,email_enc,phone_enc,email_masked,phone_masked,viewed_at,signed_at,"
          + "refused_at,canceled_at,created_at";
  private static final String FIELD_ALL =
      "id,document_id,signer_id,organization_id,account_id,environment,page,x,y,width,height";
  private static final String LINK_READ =
      "id,signer_id,organization_id,account_id,environment,origin,status,blocked_until,"
          + "read_until,replaced_by,created_at";
  private static final String LINK_INSERT =
      "id,signer_id,organization_id,account_id,environment,token_sha256,origin,status,created_at";

  /**
   * Matriz de privilégios: papel, tabela, privilégio e colunas. Nenhum papel tem {@code DELETE},
   * {@code TRUNCATE}, {@code REFERENCES} ou {@code TRIGGER}, e o {@code app_validator} não aparece.
   */
  private static final List<String> GRANT_MATRIX =
      List.of(
          "app_api document INSERT id,envelope_id,organization_id,account_id,environment,position,"
              + "name,file_id,sha256_original,storage_key_original,status",
          "app_api document SELECT " + DOCUMENT_ALL,
          "app_api document UPDATE status",
          "app_api envelope INSERT id,organization_id,account_id,environment,external_reference,"
              + "signing_order,deadline_at,allows_refusal,otp_moment,status,created_at,"
              + "status_changed_at,retention_until,image_retention_until,version",
          "app_api envelope SELECT " + ENVELOPE_ALL,
          "app_api envelope UPDATE status,status_changed_at,concluding_at,concluded_at,refused_at,"
              + "expired_at,canceled_at,cancel_reason,version",
          "app_api file INSERT id,organization_id,account_id,environment,storage_location_id,"
              + "storage_key,declared_size_bytes,status,created_at,expires_at",
          "app_api file SELECT " + FILE_ALL,
          "app_api file UPDATE size_bytes,sha256,pages,status,rejection_code",
          "app_api signature_field INSERT " + FIELD_ALL,
          "app_api signature_field SELECT " + FIELD_ALL,
          "app_api signer INSERT id,envelope_id,organization_id,account_id,environment,"
              + "external_reference,role,signing_position,status,required_evidence,otp_required,"
              + "notifications,key_ref,name_enc,email_enc,phone_enc,email_masked,phone_masked,"
              + "created_at",
          "app_api signer SELECT " + SIGNER_ALL,
          "app_api signer UPDATE status,name_enc,email_enc,phone_enc,email_masked,phone_masked,"
              + "viewed_at,signed_at,refused_at,canceled_at",
          "app_api signing_link INSERT " + LINK_INSERT,
          "app_api signing_link SELECT " + LINK_READ,
          "app_api signing_link UPDATE status,blocked_until,read_until,replaced_by",
          "app_api signing_session INSERT id,signing_link_id,organization_id,account_id,"
              + "environment,session_sha256,expires_at,created_at",
          "app_api signing_session SELECT id,signing_link_id,organization_id,account_id,"
              + "environment,expires_at,created_at",
          "app_seal document SELECT " + DOCUMENT_ALL,
          "app_seal document UPDATE sha256_pre_seal,sha256_sealed_revision,dtbs_sha256,"
              + "sha256_final,storage_key_pre_seal,storage_key_final,status",
          "app_worker document SELECT " + DOCUMENT_ALL,
          "app_worker document UPDATE status",
          "app_worker envelope SELECT " + ENVELOPE_ALL,
          "app_worker envelope UPDATE status,status_changed_at,concluding_at,concluded_at,"
              + "refused_at,expired_at,canceled_at,version",
          "app_worker file SELECT " + FILE_ALL,
          "app_worker signature_field SELECT " + FIELD_ALL,
          "app_worker signer SELECT " + SIGNER_ALL,
          "app_worker signer UPDATE status,canceled_at",
          "app_worker signing_link INSERT " + LINK_INSERT,
          "app_worker signing_link SELECT " + LINK_READ,
          "app_worker signing_link UPDATE status,read_until");

  private static MigratedPostgres database;
  private static UUID location;

  @BeforeAll
  static void migrate() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, ORG, "org", NOW);
      TenantFixtures.createAccount(admin, ACCOUNT, ORG, PRODUCTION, "account", NOW);
      location = EnvelopeFixtures.storageLocation(admin, PRODUCTION);
    }
  }

  // Matriz de grants

  @Test
  void runtimeRolesHaveExactlyTheGrantMatrix() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(grantMatrix(admin)).containsExactlyInAnyOrderElementsOf(GRANT_MATRIX);
    }
  }

  /** A matriz conta o grant de tabela e o de coluna: um grant devolvido aparece. */
  @Test
  void grantMatrixPointsToAReturnedGrant() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try {
        EnvelopeFixtures.update(admin, "GRANT UPDATE (file_id) ON public.document TO app_api");
        EnvelopeFixtures.update(admin, "GRANT DELETE ON public.signature_field TO app_worker");
        EnvelopeFixtures.update(admin, "GRANT SELECT ON public.signing_link TO app_validator");
        List<String> matrix = grantMatrix(admin);
        assertThat(matrix)
            .contains(
                "app_api document UPDATE file_id,status",
                "app_worker signature_field DELETE",
                "app_validator signing_link SELECT id,signer_id,organization_id,account_id,"
                    + "environment,token_sha256,origin,status,blocked_until,read_until,"
                    + "replaced_by,created_at")
            .doesNotContain("app_api document UPDATE status");
      } finally {
        admin.rollback();
      }
    }
  }

  private static List<String> grantMatrix(Connection admin) throws SQLException {
    return strings(
        admin,
        """
        SELECT role_name || ' ' || c.relname || ' ' || privilege || ' '
               || string_agg(a.attname, ',' ORDER BY a.attnum)
          FROM unnest(?::text[]) AS role_name,
               pg_catalog.pg_class c
          JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0
                                         AND NOT a.attisdropped,
               unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'REFERENCES']) AS privilege
         WHERE c.relnamespace = 'public'::regnamespace AND c.relname = ANY (?::text[])
           AND pg_catalog.has_column_privilege(role_name, c.oid, a.attnum, privilege)
         GROUP BY role_name, c.relname, privilege
        UNION ALL
        SELECT role_name || ' ' || c.relname || ' ' || privilege
          FROM unnest(?::text[]) AS role_name,
               pg_catalog.pg_class c,
               unnest(ARRAY['DELETE', 'TRUNCATE', 'TRIGGER']) AS privilege
         WHERE c.relnamespace = 'public'::regnamespace AND c.relname = ANY (?::text[])
           AND pg_catalog.has_table_privilege(role_name, c.oid, privilege)
         ORDER BY 1
        """,
        ROLES.toArray(String[]::new),
        TABLES.toArray(String[]::new),
        ROLES.toArray(String[]::new),
        TABLES.toArray(String[]::new));
  }

  // Troca do conteúdo depois de criado

  static Stream<Arguments> contentChanges() {
    List<String> changes =
        List.of(
            "document SET file_id = gen_random_uuid()",
            "document SET sha256_original = sha256_original || '\\x00'::bytea",
            "document SET position = position + 1",
            "document SET envelope_id = gen_random_uuid()",
            "document SET name = 'outro.pdf'",
            "document SET storage_key_original = 'documents/other'",
            "signer SET role = 'witness'",
            "signer SET key_ref = gen_random_uuid()",
            "signer SET signing_position = signing_position + 1",
            "signer SET envelope_id = gen_random_uuid()",
            "signer SET external_reference = 'outra'",
            "signature_field SET page = page + 1",
            "signature_field SET x = x + 1",
            "signature_field SET document_id = gen_random_uuid()",
            "signing_link SET token_sha256 = sha256(token_sha256)",
            "signing_link SET signer_id = gen_random_uuid()",
            "signing_session SET session_sha256 = sha256(session_sha256)",
            "signing_session SET expires_at = expires_at + interval '1 day'",
            "envelope SET external_reference = 'outra'",
            "envelope SET signing_order = 'sequential'",
            "envelope SET allows_refusal = NOT allows_refusal",
            "envelope SET created_at = created_at - interval '1 day'",
            "envelope SET created_xact = pg_current_xact_id()",
            "envelope SET purged_at = now()",
            "file SET storage_key = 'documents/other'",
            "file SET created_at = created_at - interval '1 day'");
    List<Arguments> arguments = new ArrayList<>();
    for (String role : List.of("app_api", "app_worker", "app_seal")) {
      for (String change : changes) {
        arguments.add(Arguments.of(role, change));
      }
    }
    return arguments.stream();
  }

  @ParameterizedTest(name = "{0}: {1}")
  @MethodSource("contentChanges")
  void contentOfTheCreatedEnvelopeIsNotChanged(String role, String change) throws SQLException {
    Ids ids = committedEnvelope();
    String table = change.substring(0, change.indexOf(' '));
    assertThat(asRole(role, "UPDATE public." + change + " WHERE id = ?", ids.of(table)))
        .isEqualTo("42501");
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void noRuntimeRoleDeletesAnyRow(String role) throws SQLException {
    Ids ids = committedEnvelope();
    for (String table : TABLES) {
      assertThat(asRole(role, "DELETE FROM public." + table + " WHERE id = ?", ids.of(table)))
          .as(table)
          .isEqualTo("42501");
    }
  }

  @Test
  void validFileKeepsItsContent() throws SQLException {
    Ids ids = committedEnvelope();
    try (Connection admin = database.admin()) {
      EnvelopeFixtures.update(
          admin,
          "UPDATE public.file SET status = 'valid', size_bytes = 10, sha256 = ?, pages = 1"
              + " WHERE id = ?",
          EnvelopeFixtures.randomBytes(32),
          ids.file());
    }
    for (String change :
        List.of(
            "SET sha256 = sha256(sha256)",
            "SET size_bytes = size_bytes + 1",
            "SET pages = pages + 1",
            "SET status = 'rejected', rejection_code = 'pdf_encrypted'",
            "SET status = 'awaiting_upload'")) {
      assertThat(asRole("app_api", "UPDATE public.file " + change + " WHERE id = ?", ids.file()))
          .as(change)
          .isEqualTo("EN003");
    }
    for (String role : List.of("app_worker", "app_seal")) {
      assertThat(asRole(role, "UPDATE public.file SET pages = 2 WHERE id = ?", ids.file()))
          .as(role)
          .isEqualTo("42501");
    }
  }

  @Test
  void fileAwaitingUploadIsCompletedOnce() throws SQLException {
    Ids ids = committedEnvelope();
    assertThat(
            asRole(
                "app_api",
                "UPDATE public.file SET status = 'valid', size_bytes = 10, sha256 = ?, pages = 1"
                    + " WHERE id = ?",
                EnvelopeFixtures.randomBytes(32),
                ids.file()))
        .isEqualTo("ok");
  }

  // Contato do signatário

  @ParameterizedTest
  @ValueSource(strings = {"pending", "viewed"})
  void contactChangesWhilePendingOrViewed(String state) throws SQLException {
    Ids ids = committedSignerIn(state);
    for (String change : contactChanges()) {
      assertThat(
              asRole("app_api", "UPDATE public.signer " + change + " WHERE id = ?", ids.signer()))
          .as(change)
          .isEqualTo("ok");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"signed", "refused", "canceled"})
  void contactIsFrozenAfterTheSignerLeavesPendingAndViewed(String state) throws SQLException {
    Ids ids = committedSignerIn(state);
    for (String change : contactChanges()) {
      assertThat(
              asRole("app_api", "UPDATE public.signer " + change + " WHERE id = ?", ids.signer()))
          .as(change)
          .isEqualTo("EN003");
    }
  }

  @Test
  void workerDoesNotChangeTheContact() throws SQLException {
    Ids ids = committedSignerIn("pending");
    for (String change : contactChanges()) {
      assertThat(
              asRole(
                  "app_worker", "UPDATE public.signer " + change + " WHERE id = ?", ids.signer()))
          .as(change)
          .isEqualTo("42501");
    }
  }

  private static List<String> contactChanges() {
    return List.of(
        "SET name_enc = name_enc || '\\x00'::bytea",
        "SET email_enc = email_enc || '\\x00'::bytea",
        "SET phone_enc = phone_enc || '\\x00'::bytea",
        "SET email_masked = 'o***@***.com'",
        "SET phone_masked = '+***********99'");
  }

  // Inserção tardia

  @ParameterizedTest
  @ValueSource(strings = {"document", "signer", "signature_field"})
  void contentInsertedAfterTheCreatingTransactionIsRefused(String table) throws SQLException {
    Ids ids = committedEnvelope();
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openAccount(api, TENANT);
        Ids late = newIds(IDS, location);
        EnvelopeFixtures.insert(api, "file", defaults("file", late, TENANT, NOW));
        Map<String, @Nullable Object> row = lateRow(table, ids, late);
        assertThat(SchemaConstraintsIT.insertState(api, table, row)).isEqualTo("EN003");
      } finally {
        api.rollback();
      }
    }
  }

  /** Controle: na transação que cria o envelope, documento, signatário e campo entram. */
  @ParameterizedTest
  @ValueSource(strings = {"document", "signer", "signature_field"})
  void contentInsertedInTheCreatingTransactionIsAccepted(String table) throws SQLException {
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openAccount(api, TENANT);
        Ids ids = insertAll(api, IDS, location, TENANT, NOW);
        Ids more = newIds(IDS, location);
        EnvelopeFixtures.insert(api, "file", defaults("file", more, TENANT, NOW));
        assertThat(SchemaConstraintsIT.insertState(api, table, lateRow(table, ids, more)))
            .isEqualTo("ok");
      } finally {
        api.rollback();
      }
    }
  }

  /** Signatário e documento de envelopes diferentes não formam um campo. */
  @Test
  void fieldJoinsDocumentAndSignerOfTheSameEnvelope() throws SQLException {
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openAccount(api, TENANT);
        Ids first = insertAll(api, IDS, location, TENANT, NOW);
        Ids second = insertAll(api, IDS, location, TENANT, NOW);
        Map<String, @Nullable Object> field =
            defaults("signature_field", newIds(IDS, location), TENANT, NOW);
        field.put("document_id", first.document());
        field.put("signer_id", second.signer());
        assertThat(SchemaConstraintsIT.insertState(api, "signature_field", field))
            .isEqualTo("EN003");
      } finally {
        api.rollback();
      }
    }
  }

  /** Os gatilhos valem também para o administrador, que não passa pela RLS nem pelos grants. */
  @Test
  void triggersAlsoApplyToTheAdministrator() throws SQLException {
    Ids ids = committedSignerIn("signed");
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try {
        Ids late = newIds(IDS, location);
        EnvelopeFixtures.insert(admin, "file", defaults("file", late, TENANT, NOW));
        assertThat(
                SchemaConstraintsIT.insertState(admin, "document", lateRow("document", ids, late)))
            .isEqualTo("EN003");
        assertThat(StatePaths.attempt(admin, "signer", ids.signer(), "pending", NOW.plusSeconds(9)))
            .isEqualTo("EN001");
        assertThat(
                EnvelopeFixtures.sqlState(() ->
                    EnvelopeFixtures.update(
                        admin,
                        "UPDATE public.signer SET email_masked = 'o***@***.com' WHERE id = ?",
                        ids.signer())))
            .isEqualTo("EN003");
      } finally {
        admin.rollback();
      }
    }
  }

  private static Map<String, @Nullable Object> lateRow(String table, Ids ids, Ids fresh) {
    Map<String, @Nullable Object> row = defaults(table, fresh, TENANT, NOW);
    switch (table) {
      case "document" -> {
        row.put("envelope_id", ids.envelope());
        row.put("position", 1);
      }
      case "signer" -> row.put("envelope_id", ids.envelope());
      case "signature_field" -> {
        row.put("document_id", ids.document());
        row.put("signer_id", ids.signer());
      }
      default -> throw new IllegalArgumentException(table);
    }
    return row;
  }

  // Apoio

  private static Ids committedEnvelope() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      Ids ids = insertAll(admin, IDS, location, TENANT, NOW);
      admin.commit();
      return ids;
    }
  }

  private static Ids committedSignerIn(String state) throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      Ids ids = insertAll(admin, IDS, location, TENANT, NOW);
      StatePaths.walkTo(admin, "signer", ids, state, NOW);
      admin.commit();
      return ids;
    }
  }

  /** SQLSTATE do comando do papel no contexto da conta, ou {@code ok}; sempre desfeito. */
  private static String asRole(String role, String sql, Object... parameters) throws SQLException {
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);
      try {
        openAccount(connection, TENANT);
        int changed = EnvelopeFixtures.update(connection, sql, parameters);
        return changed == 1 ? "ok" : "rows " + changed;
      } catch (SQLException e) {
        return e.getSQLState();
      } finally {
        connection.rollback();
      }
    }
  }
}
