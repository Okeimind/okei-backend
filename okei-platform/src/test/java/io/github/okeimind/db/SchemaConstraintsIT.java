package io.github.okeimind.db;

import static io.github.okeimind.db.EnvelopeFixtures.PRODUCTION;
import static io.github.okeimind.db.EnvelopeFixtures.SANDBOX;
import static io.github.okeimind.db.EnvelopeFixtures.TABLES;
import static io.github.okeimind.db.EnvelopeFixtures.defaults;
import static io.github.okeimind.db.EnvelopeFixtures.insert;
import static io.github.okeimind.db.EnvelopeFixtures.insertAll;
import static io.github.okeimind.db.EnvelopeFixtures.newIds;
import static io.github.okeimind.db.EnvelopeFixtures.openAccount;
import static io.github.okeimind.db.EnvelopeFixtures.openContext;
import static io.github.okeimind.db.EnvelopeFixtures.randomBytes;
import static io.github.okeimind.db.EnvelopeFixtures.strings;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.EnvelopeFixtures.Ids;
import io.github.okeimind.db.EnvelopeFixtures.Tenant;
import io.github.okeimind.envelopes.internal.EnvelopeRepository;
import io.github.okeimind.envelopes.internal.EnvelopeRows;
import io.github.okeimind.envelopes.internal.SigningLinkRepository;
import io.github.okeimind.envelopes.state.EnvelopeStatus;
import io.github.okeimind.files.internal.FileRepository;
import io.github.okeimind.shared.TableAccessException;
import io.github.okeimind.shared.UuidV7Generator;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.postgresql.util.PSQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Esquema das sete tabelas do envelope e do registro de idempotência: colunas, tipos e nulabilidade
 * contra uma lista fixa, índices únicos com isca e controle, índices de consulta, {@code CHECK} de
 * domínio e de coerência de estado, colunas de texto permitidas, a chave composta contra o trio
 * incoerente e o caminho de falha de gravação, que não leva a linha recusada à exceção nem ao log.
 *
 * <p>As iscas de {@code CHECK} rodam como administrador com {@code session_replication_role =
 * replica}, que desliga os gatilhos e as chaves estrangeiras na transação: só a restrição em teste
 * decide.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SchemaConstraintsIT {

  private static final Logger CARELESS_CALLER =
      LoggerFactory.getLogger("io.github.okeimind.envelopes.caller");

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-12T10:00:00.500Z"), ZoneOffset.UTC);
  private static final UuidV7Generator IDS = new UuidV7Generator(CLOCK);
  private static final Instant NOW = CLOCK.instant();

  private static final UUID ORG_X = IDS.next();
  private static final UUID ORG_Y = IDS.next();
  private static final UUID X_PROD = IDS.next();
  private static final UUID Y_PROD = IDS.next();
  private static final Tenant X = new Tenant(ORG_X, X_PROD, PRODUCTION);
  private static final Tenant Y = new Tenant(ORG_Y, Y_PROD, PRODUCTION);

  private static MigratedPostgres database;
  private static UUID location;

  /** Colunas de cada tabela: nome, tipo e nulabilidade, na ordem do catálogo. Lista fixa. */
  private static final Map<String, List<String>> COLUMNS = new LinkedHashMap<>();

  static {
    String uuidKey = "id uuid not null";
    List<String> tenant =
        List.of(
            "organization_id uuid not null",
            "account_id uuid not null",
            "environment text not null");
    COLUMNS.put(
        "file",
        concat(
            List.of(uuidKey),
            tenant,
            List.of(
                "storage_location_id uuid not null",
                "storage_key text not null",
                "declared_size_bytes bigint not null",
                "size_bytes bigint null",
                "sha256 bytea null",
                "pages integer null",
                "status text not null",
                "rejection_code text null",
                "created_at timestamp with time zone not null",
                "expires_at timestamp with time zone not null")));
    COLUMNS.put(
        "envelope",
        concat(
            List.of(uuidKey),
            tenant,
            List.of(
                "external_reference text null",
                "signing_order text not null",
                "deadline_at timestamp with time zone null",
                "allows_refusal boolean not null",
                "otp_moment text not null",
                "status text not null",
                "created_at timestamp with time zone not null",
                "status_changed_at timestamp with time zone not null",
                "concluding_at timestamp with time zone null",
                "concluded_at timestamp with time zone null",
                "refused_at timestamp with time zone null",
                "expired_at timestamp with time zone null",
                "canceled_at timestamp with time zone null",
                "cancel_reason text null",
                "retention_until timestamp with time zone null",
                "image_retention_until timestamp with time zone null",
                "purged_at timestamp with time zone null",
                "version integer not null",
                "created_xact xid8 not null")));
    COLUMNS.put(
        "document",
        concat(
            List.of(uuidKey, "envelope_id uuid not null"),
            tenant,
            List.of(
                "position integer not null",
                "name text null",
                "file_id uuid not null",
                "sha256_original bytea not null",
                "sha256_pre_seal bytea null",
                "sha256_sealed_revision bytea null",
                "dtbs_sha256 bytea null",
                "sha256_final bytea null",
                "storage_key_original text not null",
                "storage_key_pre_seal text null",
                "storage_key_final text null",
                "status text not null")));
    COLUMNS.put(
        "signer",
        concat(
            List.of(uuidKey, "envelope_id uuid not null"),
            tenant,
            List.of(
                "external_reference text null",
                "role text not null",
                "signing_position integer not null",
                "status text not null",
                "required_evidence jsonb not null",
                "otp_required boolean not null",
                "notifications jsonb not null",
                "key_ref uuid not null",
                "name_enc bytea null",
                "email_enc bytea null",
                "phone_enc bytea null",
                "email_masked text null",
                "phone_masked text null",
                "viewed_at timestamp with time zone null",
                "signed_at timestamp with time zone null",
                "refused_at timestamp with time zone null",
                "canceled_at timestamp with time zone null",
                "created_at timestamp with time zone not null")));
    COLUMNS.put(
        "signature_field",
        concat(
            List.of(uuidKey, "document_id uuid not null", "signer_id uuid not null"),
            tenant,
            List.of(
                "page integer not null",
                "x double precision not null",
                "y double precision not null",
                "width double precision not null",
                "height double precision not null")));
    COLUMNS.put(
        "signing_link",
        concat(
            List.of(uuidKey, "signer_id uuid not null"),
            tenant,
            List.of(
                "token_sha256 bytea not null",
                "origin text not null",
                "status text not null",
                "blocked_until timestamp with time zone null",
                "read_until timestamp with time zone null",
                "replaced_by uuid null",
                "created_at timestamp with time zone not null")));
    COLUMNS.put(
        "signing_session",
        concat(
            List.of(uuidKey, "signing_link_id uuid not null"),
            tenant,
            List.of(
                "session_sha256 bytea not null",
                "expires_at timestamp with time zone not null",
                "created_at timestamp with time zone not null")));
  }

  /**
   * Colunas de texto das sete tabelas. Texto livre do integrador ou mascarado: as {@code *_masked},
   * {@code external_reference}, {@code document.name}, {@code envelope.cancel_reason} e {@code
   * rejection_code}. As outras têm domínio fechado por {@code CHECK} (estados, ambiente, ordem,
   * momento do código, papel, origem) ou formato de chave de objeto, que recusa espaço, {@code @} e
   * acento. Lista fixa.
   */
  private static final List<String> TEXT_COLUMNS =
      List.of(
          "document.environment",
          "document.name",
          "document.status",
          "document.storage_key_final",
          "document.storage_key_original",
          "document.storage_key_pre_seal",
          "envelope.cancel_reason",
          "envelope.environment",
          "envelope.external_reference",
          "envelope.otp_moment",
          "envelope.signing_order",
          "envelope.status",
          "file.environment",
          "file.rejection_code",
          "file.status",
          "file.storage_key",
          "signature_field.environment",
          "signer.email_masked",
          "signer.environment",
          "signer.external_reference",
          "signer.phone_masked",
          "signer.role",
          "signer.status",
          "signing_link.environment",
          "signing_link.origin",
          "signing_link.status",
          "signing_session.environment");

  /** Colunas {@code jsonb}: configuração do signatário, sem contato. Lista fixa. */
  private static final List<String> JSONB_COLUMNS =
      List.of("signer.notifications", "signer.required_evidence");

  /** Índices de consulta e únicos, como o catálogo os descreve. Lista fixa. */
  private static final Map<String, String> INDEXES =
      Map.of(
          "envelope_created_idx",
          "CREATE INDEX envelope_created_idx ON public.envelope USING btree (account_id,"
              + " environment, created_at, id)",
          "envelope_external_reference_idx",
          "CREATE INDEX envelope_external_reference_idx ON public.envelope USING btree"
              + " (account_id, external_reference)",
          "envelope_retention_idx",
          "CREATE INDEX envelope_retention_idx ON public.envelope USING btree (retention_until)"
              + " WHERE (purged_at IS NULL)",
          "signing_link_token_sha256_key",
          "CREATE UNIQUE INDEX signing_link_token_sha256_key ON public.signing_link USING btree"
              + " (token_sha256)",
          "signing_session_session_sha256_key",
          "CREATE UNIQUE INDEX signing_session_session_sha256_key ON public.signing_session USING"
              + " btree (session_sha256)",
          "document_file_id_key",
          "CREATE UNIQUE INDEX document_file_id_key ON public.document USING btree (file_id)",
          "document_position_key",
          "CREATE UNIQUE INDEX document_position_key ON public.document USING btree (envelope_id,"
              + " \"position\")",
          "signing_link_active_key",
          "CREATE UNIQUE INDEX signing_link_active_key ON public.signing_link USING btree"
              + " (signer_id) WHERE ((status = 'active'::text) AND (origin = ANY"
              + " (ARRAY['creation'::text, 'reissue'::text])))");

  /** As migrações sobre as quais os testes rodam; a cadeia de outro administrador troca aqui. */
  MigratedPostgres migrated(PostgreSQLContainer container) throws SQLException {
    return MigratedPostgres.migrate(container);
  }

  @BeforeAll
  void migrate() throws SQLException {
    database = migrated(POSTGRES);
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, ORG_X, "org-x", NOW);
      TenantFixtures.createOrganization(admin, ORG_Y, "org-y", NOW);
      TenantFixtures.createAccount(admin, X_PROD, ORG_X, PRODUCTION, "x-prod", NOW);
      TenantFixtures.createAccount(admin, Y_PROD, ORG_Y, PRODUCTION, "y-prod", NOW);
      location = EnvelopeFixtures.storageLocation(admin, PRODUCTION);
      EnvelopeFixtures.storageLocation(admin, SANDBOX);
    }
  }

  // Colunas

  @Test
  void everyTableHasTheFixedColumnsWithTypeAndNullability() throws SQLException {
    try (Connection admin = database.admin()) {
      for (String table : TABLES) {
        assertThat(
                strings(
                    admin,
                    "SELECT a.attname || ' ' || pg_catalog.format_type(a.atttypid, a.atttypmod)"
                        + " || CASE WHEN a.attnotnull THEN ' not null' ELSE ' null' END"
                        + " FROM pg_catalog.pg_attribute a"
                        + " WHERE a.attrelid = ('public.' || ?)::regclass"
                        + " AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum",
                    table))
            .as(table)
            .containsExactlyElementsOf(COLUMNS.get(table));
      }
    }
  }

  @Test
  void tenantColumnsAreNotNullInTheSevenTables() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT c.relname || '.' || a.attname FROM pg_catalog.pg_attribute a"
                      + " JOIN pg_catalog.pg_class c ON c.oid = a.attrelid"
                      + " WHERE c.relnamespace = 'public'::regnamespace AND c.relname = ANY (?)"
                      + " AND a.attname IN ('organization_id', 'account_id', 'environment')"
                      + " AND a.attnotnull ORDER BY 1",
                  (Object) TABLES.toArray(String[]::new)))
          .hasSize(21);
    }
  }

  @Test
  void idsComeFromTheApplicationWithoutSerialIdentityOrDefault() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT c.relname || '.' || a.attname FROM pg_catalog.pg_attribute a"
                      + " JOIN pg_catalog.pg_class c ON c.oid = a.attrelid"
                      + " WHERE c.relnamespace = 'public'::regnamespace AND c.relname = ANY (?)"
                      + " AND a.attnum > 0 AND NOT a.attisdropped"
                      + " AND (a.attidentity <> '' OR a.attgenerated <> '' OR a.atthasdef)"
                      + " ORDER BY 1",
                  (Object) TABLES.toArray(String[]::new)))
          .as("só a marca da transação de criação tem valor padrão")
          .containsExactly("envelope.created_xact");
      assertThat(
              strings(
                  admin,
                  "SELECT count(*)::text FROM pg_catalog.pg_class s"
                      + " WHERE s.relkind = 'S' AND s.relnamespace = 'public'::regnamespace"))
          .containsExactly("0");
    }
  }

  // Colunas de texto e dado pessoal

  @Test
  void textColumnsAreTheFixedListAndNoneHoldsContactInClear() throws SQLException {
    try (Connection admin = database.admin()) {
      String query =
          "SELECT c.relname || '.' || a.attname FROM pg_catalog.pg_attribute a"
              + " JOIN pg_catalog.pg_class c ON c.oid = a.attrelid"
              + " WHERE c.relnamespace = 'public'::regnamespace AND c.relname = ANY (?)"
              + " AND a.attnum > 0 AND NOT a.attisdropped"
              + " AND a.atttypid = ANY (?::regtype[]) ORDER BY 1";
      assertThat(
              strings(
                  admin,
                  query,
                  TABLES.toArray(String[]::new),
                  new String[] {"text", "character varying", "character", "name"}.clone()))
          .containsExactlyElementsOf(TEXT_COLUMNS);
      assertThat(strings(admin, query, TABLES.toArray(String[]::new), new String[] {"jsonb"}))
          .containsExactlyElementsOf(JSONB_COLUMNS);
    }
  }

  // Estatística do planejador

  /**
   * Colunas pessoais, pseudonimizadas e secretas, sem estatística do planejador: alvo 0, para o
   * {@code ANALYZE} não guardar amostra dos valores em {@code pg_statistic}. Lista fixa.
   */
  private static final List<String> NO_STATISTICS_COLUMNS =
      List.of(
          "document.name",
          "envelope.cancel_reason",
          "envelope.external_reference",
          "signer.email_enc",
          "signer.email_masked",
          "signer.external_reference",
          "signer.name_enc",
          "signer.phone_enc",
          "signer.phone_masked",
          "idempotency_record.idempotency_key_sha256",
          "idempotency_record.request_sha256",
          "signing_link.token_sha256",
          "signing_session.session_sha256");

  @Test
  void sensitiveColumnsHaveStatisticsTargetZero() throws SQLException {
    try (Connection admin = database.admin()) {
      for (String column : NO_STATISTICS_COLUMNS) {
        String[] parts = column.split("\\.");
        assertThat(
                strings(
                    admin,
                    "SELECT coalesce(a.attstattarget::text, 'default') FROM pg_catalog.pg_attribute a"
                        + " WHERE a.attrelid = ('public.' || ?)::regclass AND a.attname = ?",
                    parts[0],
                    parts[1]))
            .as(column)
            .containsExactly("0");
      }
    }
  }

  /**
   * Com linhas nas sete tabelas, o {@code ANALYZE} não grava estatística das colunas sensíveis;
   * controle: grava a de {@code envelope.status}. A transação é desfeita.
   */
  @Test
  void analyzeKeepsNoSampleOfTheSensitiveColumns() throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            for (int i = 0; i < 20; i++) {
              insertAll(admin, IDS, location, i % 2 == 0 ? X : Y, NOW);
            }
            try (Statement statement = admin.createStatement()) {
              for (String table : TABLES) {
                statement.execute("ANALYZE public." + table);
              }
            }
            String query =
                "SELECT c.relname || '.' || a.attname FROM pg_catalog.pg_statistic s"
                    + " JOIN pg_catalog.pg_class c ON c.oid = s.starelid"
                    + " JOIN pg_catalog.pg_attribute a ON a.attrelid = s.starelid"
                    + " AND a.attnum = s.staattnum"
                    + " WHERE c.relnamespace = 'public'::regnamespace AND c.relname = ANY (?)"
                    + " ORDER BY 1";
            List<String> analyzed = strings(admin, query, (Object) TABLES.toArray(String[]::new));
            assertThat(analyzed).contains("envelope.status", "signer.status");
            assertThat(analyzed).doesNotContainAnyElementsOf(NO_STATISTICS_COLUMNS);
          });
    }
  }

  // Índices

  @Test
  void indexesAreTheFixedDefinitions() throws SQLException {
    try (Connection admin = database.admin()) {
      for (Map.Entry<String, String> index : INDEXES.entrySet()) {
        assertThat(
                strings(
                    admin,
                    "SELECT pg_catalog.pg_get_indexdef(('public.' || ?)::regclass)",
                    index.getKey()))
            .as(index.getKey())
            .containsExactly(index.getValue());
      }
    }
  }

  @Test
  void signingPositionHasNoUniqueIndexAndRepeatsInTheParallelEnvelope() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT i.indexrelid::regclass::text FROM pg_catalog.pg_index i"
                      + " JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid"
                      + " AND a.attnum = ANY (i.indkey)"
                      + " WHERE i.indrelid = 'public.signer'::regclass"
                      + " AND a.attname = 'signing_position'"))
          .isEmpty();
      inTransaction(
          admin,
          () -> {
            Ids ids = insertAll(admin, IDS, location, X, NOW);
            Map<String, @Nullable Object> second =
                defaults("signer", newIds(IDS, location), X, NOW);
            second.put("envelope_id", ids.envelope());
            assertThat(insert(admin, "signer", second)).isEqualTo(1);
          });
    }
  }

  @Test
  void tokenHashIsUniqueAcrossTenantsAndOnlyTheSameHashCollides() throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            Ids x = insertAll(admin, IDS, location, X, NOW);
            byte[] token =
                strings(
                        admin,
                        "SELECT encode(token_sha256, 'hex') FROM"
                            + " public.signing_link WHERE id = ?",
                        x.link())
                    .stream()
                    .map(HexFormat.of()::parseHex)
                    .findFirst()
                    .orElseThrow();
            Ids y = insertAll(admin, IDS, location, Y, NOW);

            byte[] oneBitAway = token.clone();
            oneBitAway[31] ^= 1;
            Map<String, @Nullable Object> control =
                defaults("signing_link", newIds(IDS, location), Y, NOW);
            control.put("signer_id", y.signer());
            control.put("origin", "platform_invite");
            control.put("token_sha256", oneBitAway);
            assertThat(insertState(admin, "signing_link", control)).isEqualTo("ok");

            Map<String, @Nullable Object> bait =
                defaults("signing_link", newIds(IDS, location), Y, NOW);
            bait.put("signer_id", y.signer());
            bait.put("origin", "platform_invite");
            bait.put("token_sha256", token);
            assertThat(insertState(admin, "signing_link", bait))
                .isEqualTo("23505 signing_link_token_sha256_key");
          });
    }
  }

  @Test
  void sessionHashIsUniqueAcrossTenants() throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            Ids x = insertAll(admin, IDS, location, X, NOW);
            Ids y = insertAll(admin, IDS, location, Y, NOW);
            byte[] session =
                HexFormat.of()
                    .parseHex(
                        strings(
                                admin,
                                "SELECT encode(session_sha256, 'hex') FROM public.signing_session"
                                    + " WHERE id = ?",
                                x.session())
                            .getFirst());
            Map<String, @Nullable Object> control =
                defaults("signing_session", newIds(IDS, location), Y, NOW);
            control.put("signing_link_id", y.link());
            assertThat(insertState(admin, "signing_session", control)).isEqualTo("ok");
            Map<String, @Nullable Object> bait =
                defaults("signing_session", newIds(IDS, location), Y, NOW);
            bait.put("signing_link_id", y.link());
            bait.put("session_sha256", session);
            assertThat(insertState(admin, "signing_session", bait))
                .isEqualTo("23505 signing_session_session_sha256_key");
          });
    }
  }

  @Test
  void aFileBecomesOneDocumentAndAPositionHoldsOneDocument() throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            Ids ids = insertAll(admin, IDS, location, X, NOW);
            Ids other = newIds(IDS, location);
            insert(admin, "file", defaults("file", other, X, NOW));

            Map<String, @Nullable Object> sameFile =
                defaults("document", newIds(IDS, location), X, NOW);
            sameFile.put("envelope_id", ids.envelope());
            sameFile.put("position", 1);
            sameFile.put("file_id", ids.file());
            assertThat(insertState(admin, "document", sameFile))
                .isEqualTo("23505 document_file_id_key");

            Map<String, @Nullable Object> samePosition =
                defaults("document", newIds(IDS, location), X, NOW);
            samePosition.put("envelope_id", ids.envelope());
            samePosition.put("position", 0);
            samePosition.put("file_id", other.file());
            assertThat(insertState(admin, "document", samePosition))
                .isEqualTo("23505 document_position_key");

            Map<String, @Nullable Object> control =
                defaults("document", newIds(IDS, location), X, NOW);
            control.put("envelope_id", ids.envelope());
            control.put("position", 1);
            control.put("file_id", other.file());
            assertThat(insertState(admin, "document", control)).isEqualTo("ok");
          });
    }
  }

  @Test
  void oneActiveLinkPerSignerAmongCreationAndReissue() throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            Ids ids = insertAll(admin, IDS, location, X, NOW);
            for (String origin : List.of("creation", "reissue")) {
              assertThat(insertState(admin, "signing_link", link(ids, origin)))
                  .as(origin)
                  .isEqualTo("23505 signing_link_active_key");
            }
            for (String origin : List.of("platform_invite", "platform_reminder")) {
              assertThat(insertState(admin, "signing_link", link(ids, origin)))
                  .as(origin)
                  .isEqualTo("ok");
            }
            // Reemissão: o link antigo sai de active, o novo entra e o antigo aponta para ele.
            EnvelopeFixtures.update(
                admin,
                "UPDATE public.signing_link SET status = 'replaced' WHERE id = ?",
                ids.link());
            Map<String, @Nullable Object> reissue = link(ids, "reissue");
            assertThat(insertState(admin, "signing_link", reissue)).isEqualTo("ok");
            assertThat(
                    EnvelopeFixtures.update(
                        admin,
                        "UPDATE public.signing_link SET replaced_by = ? WHERE id = ?",
                        reissue.get("id"),
                        ids.link()))
                .isEqualTo(1);
          });
    }
  }

  private static Map<String, @Nullable Object> link(Ids ids, String origin) {
    Map<String, @Nullable Object> row = defaults("signing_link", newIds(IDS, location), X, NOW);
    row.put("signer_id", ids.signer());
    row.put("origin", origin);
    return row;
  }

  /** O substituto de um link é link do mesmo signatário. */
  @Test
  void replacementLinkBelongsToTheSameSigner() throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            Ids first = insertAll(admin, IDS, location, X, NOW);
            Ids second = insertAll(admin, IDS, location, X, NOW);
            assertThat(
                    EnvelopeFixtures.sqlState(() ->
                        EnvelopeFixtures.update(
                            admin,
                            "UPDATE public.signing_link SET status = 'replaced',"
                                + " replaced_by = ? WHERE id = ?",
                            second.link(),
                            first.link())))
                .isEqualTo("23503");
          });
    }
  }

  // CHECK de domínio e de coerência

  static Stream<Arguments> checkBaits() {
    Instant later = NOW.plusSeconds(60);
    List<Arguments> baits = new ArrayList<>();
    // file
    baits.add(bait("file", "file_status_check", Map.of("status", "uploaded")));
    baits.add(bait("file", "file_environment_check", Map.of("environment", "staging")));
    baits.add(bait("file", "file_storage_key_check", Map.of("storage_key", "docs/a b@x.com")));
    baits.add(bait("file", "file_storage_key_check", Map.of("storage_key", "docs/../x")));
    baits.add(bait("file", "file_storage_key_check", Map.of("storage_key", "a".repeat(1025))));
    baits.add(bait("file", "file_declared_size_bytes_check", Map.of("declared_size_bytes", -1L)));
    baits.add(bait("file", "file_size_bytes_check", Map.of("size_bytes", -1L)));
    baits.add(bait("file", "file_sha256_check", Map.of("sha256", randomBytes(31))));
    baits.add(bait("file", "file_pages_check", Map.of("pages", 0)));
    baits.add(
        bait(
            "file",
            "file_rejection_code_check",
            Map.of("status", "rejected", "rejection_code", "Bad Code")));
    baits.add(bait("file", "file_valid_check", Map.of("status", "valid")));
    baits.add(bait("file", "file_rejected_check", Map.of("status", "rejected")));
    baits.add(bait("file", "file_rejected_check", Map.of("rejection_code", "pdf_encrypted")));
    // envelope
    baits.add(bait("envelope", "envelope_status_check", Map.of("status", "cancelled")));
    baits.add(bait("envelope", "envelope_signing_order_check", Map.of("signing_order", "random")));
    baits.add(bait("envelope", "envelope_otp_moment_check", Map.of("otp_moment", "never")));
    baits.add(
        bait("envelope", "envelope_external_reference_check", Map.of("external_reference", "")));
    baits.add(
        bait(
            "envelope",
            "envelope_external_reference_check",
            Map.of("external_reference", "r".repeat(256))));
    baits.add(bait("envelope", "envelope_version_check", Map.of("version", 0)));
    baits.add(
        bait(
            "envelope",
            "envelope_status_changed_at_check",
            Map.of("status_changed_at", NOW.minusMillis(1))));
    baits.add(
        bait(
            "envelope",
            "envelope_cancel_reason_check",
            Map.of("status", "canceled", "canceled_at", NOW, "cancel_reason", "c".repeat(501))));
    baits.add(
        bait("envelope", "envelope_cancel_reason_status_check", Map.of("cancel_reason", "motivo")));
    baits.add(bait("envelope", "envelope_concluding_at_check", Map.of("concluding_at", later)));
    baits.add(bait("envelope", "envelope_concluding_at_check", Map.of("status", "concluding")));
    baits.add(
        bait(
            "envelope",
            "envelope_concluding_at_check",
            Map.of("status", "completed", "concluded_at", later)));
    baits.add(
        bait(
            "envelope",
            "envelope_concluded_at_check",
            Map.of("status", "completed", "concluding_at", later)));
    baits.add(
        bait(
            "envelope",
            "envelope_concluded_at_check",
            Map.of("status", "concluding", "concluding_at", later, "concluded_at", later)));
    baits.add(bait("envelope", "envelope_refused_at_check", Map.of("status", "refused")));
    baits.add(bait("envelope", "envelope_refused_at_check", Map.of("refused_at", later)));
    baits.add(bait("envelope", "envelope_expired_at_check", Map.of("status", "expired")));
    baits.add(bait("envelope", "envelope_expired_at_check", Map.of("expired_at", later)));
    baits.add(bait("envelope", "envelope_canceled_at_check", Map.of("status", "canceled")));
    baits.add(bait("envelope", "envelope_canceled_at_check", Map.of("canceled_at", later)));
    baits.add(
        bait(
            "envelope",
            "envelope_canceled_at_check",
            Map.of("status", "refused", "refused_at", later, "canceled_at", later)));
    // document
    baits.add(bait("document", "document_status_check", Map.of("status", "sealed")));
    baits.add(bait("document", "document_position_check", Map.of("position", -1)));
    baits.add(bait("document", "document_name_check", Map.of("name", "")));
    baits.add(bait("document", "document_name_check", Map.of("name", "n".repeat(256))));
    baits.add(
        bait("document", "document_sha256_check", Map.of("sha256_original", randomBytes(31))));
    baits.add(bait("document", "document_sha256_check", Map.of("sha256_final", randomBytes(33))));
    baits.add(bait("document", "document_sha256_check", Map.of("dtbs_sha256", randomBytes(16))));
    baits.add(
        bait("document", "document_storage_key_check", Map.of("storage_key_original", "a b.pdf")));
    baits.add(
        bait("document", "document_storage_key_check", Map.of("storage_key_final", "docs/./x")));
    // signer
    baits.add(bait("signer", "signer_status_check", Map.of("status", "signing")));
    baits.add(bait("signer", "signer_role_check", Map.of("role", "admin")));
    baits.add(bait("signer", "signer_signing_position_check", Map.of("signing_position", 0)));
    baits.add(bait("signer", "signer_external_reference_check", Map.of("external_reference", "")));
    baits.add(bait("signer", "signer_name_enc_check", Map.of("name_enc", randomBytes(28))));
    baits.add(
        bait(
            "signer",
            "signer_email_enc_check",
            Map.of("email_enc", "s.test@example.com".getBytes(StandardCharsets.UTF_8))));
    baits.add(
        bait(
            "signer",
            "signer_phone_enc_check",
            Map.of("phone_enc", "+5511900000000".getBytes(StandardCharsets.UTF_8))));
    Map<String, @Nullable Object> noContact = new LinkedHashMap<>();
    noContact.put("email_enc", null);
    noContact.put("email_masked", null);
    noContact.put("phone_enc", null);
    noContact.put("phone_masked", null);
    baits.add(bait("signer", "signer_contact_check", noContact));
    Map<String, @Nullable Object> maskedWithoutCipher = new LinkedHashMap<>();
    maskedWithoutCipher.put("email_enc", null);
    baits.add(bait("signer", "signer_email_masked_check", maskedWithoutCipher));
    baits.add(bait("signer", "signer_phone_masked_check", Map.of("phone_masked", "")));
    baits.add(bait("signer", "signer_viewed_at_check", Map.of("status", "viewed")));
    baits.add(bait("signer", "signer_signed_at_check", Map.of("status", "signed")));
    baits.add(bait("signer", "signer_signed_at_check", Map.of("signed_at", later)));
    baits.add(bait("signer", "signer_refused_at_check", Map.of("status", "refused")));
    baits.add(bait("signer", "signer_refused_at_check", Map.of("refused_at", later)));
    baits.add(bait("signer", "signer_canceled_at_check", Map.of("status", "canceled")));
    baits.add(bait("signer", "signer_canceled_at_check", Map.of("canceled_at", later)));
    // signature_field
    baits.add(bait("signature_field", "signature_field_page_check", Map.of("page", 0)));
    baits.add(bait("signature_field", "signature_field_size_check", Map.of("width", 0.0)));
    baits.add(bait("signature_field", "signature_field_size_check", Map.of("height", -1.0)));
    baits.add(bait("signature_field", "signature_field_size_check", Map.of("width", Double.NaN)));
    baits.add(bait("signature_field", "signature_field_position_check", Map.of("x", Double.NaN)));
    baits.add(
        bait(
            "signature_field",
            "signature_field_position_check",
            Map.of("y", Double.POSITIVE_INFINITY)));
    // signing_link e signing_session
    baits.add(bait("signing_link", "signing_link_status_check", Map.of("status", "open")));
    baits.add(bait("signing_link", "signing_link_origin_check", Map.of("origin", "email")));
    baits.add(
        bait(
            "signing_link",
            "signing_link_token_sha256_check",
            Map.of("token_sha256", randomBytes(31))));
    baits.add(
        bait(
            "signing_session",
            "signing_session_session_sha256_check",
            Map.of("session_sha256", randomBytes(33))));
    return baits.stream();
  }

  private static Arguments bait(
      String table, String constraint, Map<String, ? extends @Nullable Object> overrides) {
    return Arguments.of(table + " " + overrides.keySet(), table, overrides, constraint);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("checkBaits")
  void eachCheckRefusesItsBait(
      String description, String table, Map<String, @Nullable Object> overrides, String constraint)
      throws SQLException {
    assertThat(checkedInsert(table, overrides)).isEqualTo("23514 " + constraint);
  }

  static Stream<Arguments> checkControls() {
    Instant later = NOW.plusSeconds(60);
    Map<String, @Nullable Object> phoneOnly = new LinkedHashMap<>();
    phoneOnly.put("email_enc", null);
    phoneOnly.put("email_masked", null);
    return Stream.of(
        Arguments.of("file", Map.of()),
        Arguments.of("file", Map.of("declared_size_bytes", 0L)),
        Arguments.of(
            "file",
            Map.of("status", "valid", "size_bytes", 0L, "sha256", randomBytes(32), "pages", 1)),
        Arguments.of("file", Map.of("status", "rejected", "rejection_code", "pdf_encrypted")),
        Arguments.of("envelope", Map.of()),
        Arguments.of("envelope", Map.of("external_reference", "r".repeat(255))),
        Arguments.of(
            "envelope",
            Map.of("status", "canceled", "canceled_at", later, "cancel_reason", "c".repeat(500))),
        Arguments.of("envelope", Map.of("status", "concluding", "concluding_at", later)),
        Arguments.of(
            "envelope",
            Map.of("status", "completed", "concluding_at", later, "concluded_at", later)),
        Arguments.of("envelope", Map.of("status", "refused", "refused_at", later)),
        Arguments.of("envelope", Map.of("status", "expired", "expired_at", later)),
        Arguments.of("document", Map.of()),
        Arguments.of("document", Map.of("position", 0, "name", "n".repeat(255))),
        Arguments.of("signer", Map.of()),
        Arguments.of("signer", phoneOnly),
        Arguments.of("signer", Map.of("status", "viewed", "viewed_at", later)),
        Arguments.of("signer", Map.of("status", "signed", "signed_at", later)),
        Arguments.of("signature_field", Map.of("x", -10.0, "y", 0.0)),
        Arguments.of("signing_link", Map.of()),
        Arguments.of("signing_session", Map.of()));
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("checkControls")
  void validRowsPassTheChecks(String table, Map<String, @Nullable Object> overrides)
      throws SQLException {
    assertThat(checkedInsert(table, overrides)).isEqualTo("ok");
  }

  /** Grava uma linha com os valores trocados, sem gatilhos nem chaves estrangeiras, e desfaz. */
  private static String checkedInsert(String table, Map<String, @Nullable Object> overrides)
      throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("SET LOCAL session_replication_role = replica");
        Map<String, @Nullable Object> row = defaults(table, newIds(IDS, location), X, NOW);
        row.putAll(overrides);
        return insertState(admin, table, row);
      } finally {
        admin.rollback();
      }
    }
  }

  // Trio de tenant incoerente

  /**
   * A conta de uma organização gravada com o {@code organization_id} de outra é recusada pela chave
   * composta, pelo {@code app_api} com SQL direto, também com o contexto montado com o trio errado.
   */
  @Test
  void envelopeWithTheAccountOfAnotherOrganizationIsRefusedByTheCompositeKey() throws SQLException {
    Map<String, @Nullable Object> row =
        defaults("envelope", newIds(IDS, location), new Tenant(ORG_Y, X_PROD, PRODUCTION), NOW);
    for (String scope : List.of("org", "account")) {
      try (Connection api = database.connectAs("app_api")) {
        api.setAutoCommit(false);
        try {
          openContext(api, scope, PRODUCTION, ORG_Y, scope.equals("org") ? null : X_PROD);
          assertThat(insertState(api, "envelope", row))
              .as(scope)
              .isEqualTo("23503 envelope_account_fkey");
        } finally {
          api.rollback();
        }
      }
    }
    // Controle: o mesmo envelope com o trio da conta passa.
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openAccount(api, X);
        assertThat(
                insertState(api, "envelope", defaults("envelope", newIds(IDS, location), X, NOW)))
            .isEqualTo("ok");
      } finally {
        api.rollback();
      }
    }
  }

  /** A linha filha não aponta para a mãe de outra conta: a chave inclui o trio de tenant. */
  @Test
  void childRowsReferenceTheParentWithTheSameTenant() throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            Ids x = insertAll(admin, IDS, location, X, NOW);
            Ids y = newIds(IDS, location);
            insert(admin, "file", defaults("file", y, Y, NOW));
            insert(admin, "envelope", defaults("envelope", y, Y, NOW));
            Map<String, @Nullable Object> document = defaults("document", y, Y, NOW);
            document.put("envelope_id", x.envelope());
            document.put("position", 1);
            assertThat(insertState(admin, "document", document))
                .isEqualTo("23503 document_envelope_fkey");
            Map<String, @Nullable Object> signer = defaults("signer", y, Y, NOW);
            signer.put("envelope_id", x.envelope());
            assertThat(insertState(admin, "signer", signer))
                .isEqualTo("23503 signer_envelope_fkey");
          });
    }
  }

  // Dado pessoal em claro e caminho de falha

  /**
   * E-mail e telefone em claro, curtos, nas colunas cifradas: o {@code app_api} com SQL direto é
   * recusado pelo {@code CHECK} de formato. Controle: o texto cifrado passa.
   */
  @Test
  void contactInClearIsRefusedForTheRuntimeRole() throws SQLException {
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openAccount(api, X);
        Ids ids = newIds(IDS, location);
        insert(api, "file", defaults("file", ids, X, NOW));
        insert(api, "envelope", defaults("envelope", ids, X, NOW));
        api.setSavepoint();
        for (Map.Entry<String, String> plain :
            Map.of("email_enc", "s.test@example.com", "phone_enc", "+5511900000000").entrySet()) {
          Map<String, @Nullable Object> signer = defaults("signer", ids, X, NOW);
          signer.put(plain.getKey(), plain.getValue().getBytes(StandardCharsets.UTF_8));
          var savepoint = api.setSavepoint();
          assertThat(insertState(api, "signer", signer))
              .isEqualTo("23514 signer_" + plain.getKey() + "_check");
          api.rollback(savepoint);
        }
        assertThat(insertState(api, "signer", defaults("signer", ids, X, NOW))).isEqualTo("ok");
      } finally {
        api.rollback();
      }
    }
  }

  /**
   * Caminho de falha de gravação com o driver real: cada gravação recusada leva um canário nas
   * colunas de texto livre, cifradas, de hash e de chave de objeto. Pelo administrador, que não
   * passa pela RLS, a mensagem do PostgreSQL traz a linha ("Failing row contains", controle de que
   * o canário chega ao driver). Pelo {@code app_api}, o PostgreSQL já omite a linha, porque a
   * tabela tem RLS. Nos dois casos, a exceção do repositório e o log do chamador que a anexa não
   * trazem o canário em nenhuma forma.
   */
  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"admin", "app_api"})
  void failedWritesThroughTheRepositoriesLeaveNoRowDataInExceptionsOrLogs(String role)
      throws Exception {
    String canary = "canary" + UUID.randomUUID().toString().replace("-", "");
    byte[] cipherCanary = ("\u0001" + canary + canary).getBytes(StandardCharsets.UTF_8);
    byte[] hashCanary = canaryHash(canary);
    Set<String> forms = forms(canary, cipherCanary, hashCanary);
    List<String> exceptionTexts = new ArrayList<>();
    String driverText;
    List<String> lines;

    try (RawLogCapture captured = RawLogCapture.start();
        Connection connection =
            role.equals("admin") ? database.admin() : database.connectAs(role)) {
      connection.setAutoCommit(false);
      SingleConnectionDataSource dataSource = new SingleConnectionDataSource(connection, true);
      EnvelopeRepository envelopes = new EnvelopeRepository(dataSource);
      SigningLinkRepository links = new SigningLinkRepository(dataSource);
      FileRepository files = new FileRepository(dataSource);
      EnvelopeRows.Tenant tenant = new EnvelopeRows.Tenant(ORG_X, X_PROD, PRODUCTION);
      try {
        openAccount(connection, X);
        Ids ids = newIds(IDS, location);
        Consumer<Runnable> attempt =
            write -> {
              try {
                var savepoint = connection.setSavepoint();
                try {
                  write.run();
                  throw new AssertionError("the write did not fail");
                } catch (TableAccessException e) {
                  exceptionTexts.add(textOf(e));
                  CARELESS_CALLER.warn("write failed: " + e, e);
                } finally {
                  connection.rollback(savepoint);
                }
              } catch (SQLException e) {
                throw new IllegalStateException(e);
              }
            };
        Instant expires = NOW.plus(Duration.ofDays(7));

        // file: chave de objeto com o canário e tamanho negativo; código de recusa inválido
        attempt.accept(() ->
            files.insert(
                new FileRepository.NewFile(
                    ids.file(),
                    ORG_X,
                    X_PROD,
                    PRODUCTION,
                    location,
                    "documents/" + canary,
                    -1,
                    NOW,
                    expires)));
        files.insert(
            new FileRepository.NewFile(
                ids.file(),
                ORG_X,
                X_PROD,
                PRODUCTION,
                location,
                "documents/" + canary,
                10,
                NOW,
                expires));
        attempt.accept(() -> files.markRejected(ids.file(), canary + " Bad"));
        // envelope: referência com o canário e ordem inválida
        attempt.accept(() ->
            envelopes.insertEnvelope(
                new EnvelopeRows.NewEnvelope(
                    ids.envelope(),
                    tenant,
                    canary,
                    "random",
                    null,
                    false,
                    "before_content",
                    NOW,
                    null,
                    null)));
        envelopes.insertEnvelope(
            new EnvelopeRows.NewEnvelope(
                ids.envelope(),
                tenant,
                canary,
                "parallel",
                null,
                true,
                "before_content",
                NOW,
                null,
                null));
        // documento: nome com o canário e posição negativa
        attempt.accept(() ->
            envelopes.insertDocument(
                new EnvelopeRows.NewDocument(
                    ids.document(),
                    ids.envelope(),
                    tenant,
                    -1,
                    canary + ".pdf",
                    ids.file(),
                    hashCanary.clone(),
                    "documents/" + canary)));
        envelopes.insertDocument(
            new EnvelopeRows.NewDocument(
                ids.document(),
                ids.envelope(),
                tenant,
                0,
                canary + ".pdf",
                ids.file(),
                randomBytes(32),
                "documents/" + canary));
        // signatário: contato cifrado e referência com o canário, papel inválido
        attempt.accept(() ->
            envelopes.insertSigner(
                new EnvelopeRows.NewSigner(
                    ids.signer(),
                    ids.envelope(),
                    tenant,
                    canary,
                    "admin",
                    1,
                    "[]",
                    true,
                    "{}",
                    UUID.randomUUID(),
                    cipherCanary,
                    cipherCanary,
                    cipherCanary,
                    "s***@***.com",
                    "+***00",
                    NOW)));
        envelopes.insertSigner(
            new EnvelopeRows.NewSigner(
                ids.signer(),
                ids.envelope(),
                tenant,
                canary,
                "party",
                1,
                "[]",
                true,
                "{}",
                UUID.randomUUID(),
                cipherCanary,
                cipherCanary,
                cipherCanary,
                "s***@***.com",
                "+***00",
                NOW));
        // campo de assinatura: página zero
        attempt.accept(() ->
            envelopes.insertSignatureField(
                new EnvelopeRows.NewSignatureField(
                    ids.field(), ids.document(), ids.signer(), tenant, 0, 1, 1, 1, 1)));
        // link e sessão: hash de 33 bytes com o canário
        attempt.accept(() ->
            links.insertLink(
                new EnvelopeRows.NewSigningLink(
                    ids.link(), ids.signer(), tenant, hashCanary, "creation", NOW)));
        links.insertLink(
            new EnvelopeRows.NewSigningLink(
                ids.link(), ids.signer(), tenant, randomBytes(32), "creation", NOW));
        attempt.accept(() ->
            links.insertSession(
                new EnvelopeRows.NewSigningSession(
                    ids.session(), ids.link(), tenant, hashCanary, NOW.plusSeconds(10), NOW)));
        // UPDATE: motivo do cancelamento acima de 500 caracteres, com o canário
        String reason = (canary + " ").repeat(500 / canary.length() + 1);
        attempt.accept(() ->
            envelopes.changeEnvelopeStatus(
                ids.envelope(),
                EnvelopeStatus.IN_PROGRESS,
                EnvelopeStatus.CANCELED,
                NOW.plusSeconds(1),
                reason));
        // UPDATE do documento com o nome do canário na linha, pelo SQL direto do driver
        driverText =
            driverFailure(
                connection,
                "UPDATE public.document SET position = -1 WHERE id = ?",
                ids.document());
      } finally {
        connection.rollback();
      }
      lines = captured.lines();
    }

    assertThat(exceptionTexts).hasSize(9);
    if (role.equals("admin")) {
      assertThat(driverText)
          .as("controle: sem RLS, a mensagem do PostgreSQL traz a linha com o canário")
          .contains("Failing row contains")
          .contains(canary);
    } else {
      assertThat(driverText).doesNotContain("Failing row contains").doesNotContain(canary);
    }
    String output = String.join("", lines) + String.join("", exceptionTexts);
    assertThat(forms.stream().filter(output::contains))
        .as("canary in logs or exceptions")
        .isEmpty();
    assertThat(output).doesNotContain("Failing row contains");
    assertThat(exceptionTexts)
        .allSatisfy(text -> assertThat(text).matches("(?s).*failed with SQLSTATE \\w{5}\\n"));
  }

  /** Valor de 33 bytes, um a mais que o hash, que começa com os bytes do canário. */
  private static byte[] canaryHash(String canary) {
    byte[] bytes = new byte[33];
    byte[] source = canary.getBytes(StandardCharsets.UTF_8);
    System.arraycopy(source, 0, bytes, 0, Math.min(33, source.length));
    return bytes;
  }

  private static Set<String> forms(String canary, byte[] cipherCanary, byte[] hashCanary) {
    Set<String> forms = new LinkedHashSet<>();
    forms.add(canary);
    forms.add(HexFormat.of().formatHex(canary.getBytes(StandardCharsets.UTF_8)));
    forms.add(HexFormat.of().formatHex(cipherCanary).substring(2, 40));
    forms.add(HexFormat.of().formatHex(hashCanary).substring(0, 40));
    forms.add(Base64.getEncoder().encodeToString(canary.getBytes(StandardCharsets.UTF_8)));
    return forms;
  }

  private static String driverFailure(Connection connection, String sql, Object... parameters)
      throws SQLException {
    var savepoint = connection.setSavepoint();
    try {
      EnvelopeFixtures.update(connection, sql, parameters);
      throw new AssertionError("the direct write did not fail");
    } catch (SQLException e) {
      return textOf(e);
    } finally {
      connection.rollback(savepoint);
    }
  }

  private static String textOf(Throwable error) {
    StringBuilder text = new StringBuilder();
    for (Throwable current = error; current != null; current = current.getCause()) {
      text.append(current).append('\n');
    }
    return text.toString();
  }

  // Apoio

  /** SQLSTATE e restrição do {@code INSERT}, ou {@code ok}. Desfaz a falha com um savepoint. */
  static String insertState(Connection connection, String table, Map<String, @Nullable Object> row)
      throws SQLException {
    boolean transactional = !connection.getAutoCommit();
    var savepoint = transactional ? connection.setSavepoint() : null;
    try {
      insert(connection, table, row);
      return "ok";
    } catch (PSQLException e) {
      if (savepoint != null) {
        connection.rollback(savepoint);
      }
      String constraint =
          e.getServerErrorMessage() == null ? null : e.getServerErrorMessage().getConstraint();
      return e.getSQLState() + (constraint == null ? "" : " " + constraint);
    }
  }

  private static void inTransaction(Connection admin, EnvelopeFixtures.SqlCall work)
      throws SQLException {
    admin.setAutoCommit(false);
    try {
      work.run();
    } finally {
      admin.rollback();
      admin.setAutoCommit(true);
    }
  }

  @SafeVarargs
  private static List<String> concat(List<String>... parts) {
    List<String> all = new ArrayList<>();
    for (List<String> part : parts) {
      all.addAll(part);
    }
    return all;
  }

  @Test
  void repositoryRefusesACancelReasonOutsideTheCanceledTransition() {
    EnvelopeRepository repository = new EnvelopeRepository(new SingleConnectionDataSource());
    assertThatThrownBy(() ->
            repository.changeEnvelopeStatus(
                UUID.randomUUID(),
                EnvelopeStatus.IN_PROGRESS,
                EnvelopeStatus.REFUSED,
                NOW,
                "motivo"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // idempotency_record

  /** Colunas do registro de idempotência, na ordem do catálogo. Lista fixa. */
  private static final List<String> IDEMPOTENCY_COLUMNS =
      List.of(
          "id uuid not null",
          "organization_id uuid not null",
          "account_id uuid null",
          "environment text not null",
          "owner_type text not null",
          "owner_id uuid not null",
          "method text not null",
          "route text not null",
          "idempotency_key_sha256 bytea not null",
          "request_sha256 bytea not null",
          "resource_type text not null",
          "resource_id uuid not null",
          "status_http smallint not null",
          "created_at timestamp with time zone not null",
          "expires_at timestamp with time zone not null");

  /**
   * Colunas de texto, binárias e JSON do registro. Nenhuma guarda corpo de requisição nem de
   * resposta, e nenhuma guarda estado intermediário. Lista fixa.
   */
  private static final List<String> IDEMPOTENCY_VARIABLE_COLUMNS =
      List.of(
          "environment text",
          "owner_type text",
          "method text",
          "route text",
          "idempotency_key_sha256 bytea",
          "request_sha256 bytea",
          "resource_type text");

  @Test
  void idempotencyRecordHasTheFixedColumnsWithoutBodyNorState() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT a.attname || ' ' || pg_catalog.format_type(a.atttypid, a.atttypmod)"
                      + " || CASE WHEN a.attnotnull THEN ' not null' ELSE ' null' END"
                      + " FROM pg_catalog.pg_attribute a"
                      + " WHERE a.attrelid = 'public.idempotency_record'::regclass"
                      + " AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum"))
          .containsExactlyElementsOf(IDEMPOTENCY_COLUMNS);
      assertThat(
              strings(
                  admin,
                  "SELECT a.attname || ' ' || pg_catalog.format_type(a.atttypid, NULL)"
                      + " FROM pg_catalog.pg_attribute a"
                      + " WHERE a.attrelid = 'public.idempotency_record'::regclass"
                      + " AND a.attnum > 0 AND NOT a.attisdropped"
                      + " AND a.atttypid = ANY ('{text,bytea,json,jsonb,varchar,bpchar}'::regtype[])"
                      + " ORDER BY a.attnum"))
          .containsExactlyElementsOf(IDEMPOTENCY_VARIABLE_COLUMNS);
      assertThat(
              strings(
                  admin,
                  "SELECT a.attname FROM pg_catalog.pg_attribute a"
                      + " WHERE a.attrelid = 'public.idempotency_record'::regclass"
                      + " AND a.attnum > 0 AND (a.atthasdef OR a.attidentity <> ''"
                      + " OR a.attgenerated <> '')"))
          .as("sem DEFAULT: id e instantes vêm da aplicação")
          .isEmpty();
    }
  }

  @Test
  void idempotencyRecordIndexesAreTheFixedDefinitions() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT pg_catalog.pg_get_indexdef(i.indexrelid) FROM pg_catalog.pg_index i"
                      + " WHERE i.indrelid = 'public.idempotency_record'::regclass ORDER BY 1"))
          .containsExactly(
              "CREATE INDEX idempotency_record_tenant_idx ON public.idempotency_record USING btree"
                  + " (organization_id, account_id)",
              "CREATE UNIQUE INDEX idempotency_record_key ON public.idempotency_record USING btree"
                  + " (environment, owner_type, owner_id, method, route, idempotency_key_sha256)",
              "CREATE UNIQUE INDEX idempotency_record_pkey ON public.idempotency_record USING"
                  + " btree (id)");
    }
  }

  /**
   * Duas linhas iguais são recusadas pelo índice; a mesma chave, rota e dono em produção e no
   * sandbox são aceitas, porque o ambiente faz parte da unicidade.
   */
  @Test
  void idempotencyRecordUniquenessIncludesTheEnvironment() throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            Map<String, @Nullable Object> organizationRow = idempotencyRow(X);
            organizationRow.put("owner_type", "organization");
            organizationRow.put("owner_id", ORG_X);
            organizationRow.put("account_id", null);
            insertIdempotency(admin, organizationRow);

            Map<String, @Nullable Object> sandbox = new LinkedHashMap<>(organizationRow);
            sandbox.put("id", IDS.next());
            sandbox.put("environment", SANDBOX);
            sandbox.put("resource_id", IDS.next());
            insertIdempotency(admin, sandbox);

            Map<String, @Nullable Object> twin = new LinkedHashMap<>(organizationRow);
            twin.put("id", IDS.next());
            assertThat(idempotencyFailure(admin, twin)).isEqualTo("23505");

            Map<String, @Nullable Object> accountRow = idempotencyRow(X);
            insertIdempotency(admin, accountRow);
            Map<String, @Nullable Object> accountTwin = new LinkedHashMap<>(accountRow);
            accountTwin.put("id", IDS.next());
            accountTwin.put("request_sha256", randomBytes(32));
            assertThat(idempotencyFailure(admin, accountTwin)).isEqualTo("23505");
          });
    }
  }

  static Stream<Arguments> idempotencyBaits() {
    return Stream.of(
        Arguments.of("owner_id de outra conta", Map.of("owner_id", Y_PROD)),
        Arguments.of("dono conta sem conta", nullable("account_id", null)),
        Arguments.of(
            "dono organização com outra organização",
            Map.of("owner_type", "organization", "owner_id", ORG_Y)),
        Arguments.of("dono desconhecido", Map.of("owner_type", "credential")),
        Arguments.of("hash do pedido curto", Map.of("request_sha256", new byte[31])),
        Arguments.of("hash do pedido longo", Map.of("request_sha256", new byte[33])),
        Arguments.of("hash da chave curto", Map.of("idempotency_key_sha256", new byte[16])),
        Arguments.of("status abaixo de 200", Map.of("status_http", (short) 199)),
        Arguments.of("status acima de 299", Map.of("status_http", (short) 300)),
        Arguments.of("método que não é POST", Map.of("method", "GET")),
        Arguments.of("rota sem barra", Map.of("route", "v1/x")),
        Arguments.of("tipo de recurso fora do formato", Map.of("resource_type", "Widget")),
        Arguments.of("ambiente desconhecido", Map.of("environment", "staging")),
        Arguments.of("validade diferente de 24 h", Map.of("expires_at", NOW.plusSeconds(3600))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("idempotencyBaits")
  void idempotencyRecordChecksRefuseTheirBaits(
      String description, Map<String, @Nullable Object> overrides) throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            Map<String, @Nullable Object> row = idempotencyRow(X);
            row.putAll(overrides);
            assertThat(idempotencyFailure(admin, row)).isEqualTo("23514");
          });
    }
  }

  @Test
  void idempotencyRecordValidRowsPassTheChecks() throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            insertIdempotency(admin, idempotencyRow(X));
            Map<String, @Nullable Object> onBehalf = idempotencyRow(X);
            onBehalf.put("owner_type", "organization");
            onBehalf.put("owner_id", ORG_X);
            insertIdempotency(admin, onBehalf);
          });
    }
  }

  /** Com linhas no registro, o {@code ANALYZE} não grava estatística dos dois hashes. */
  @Test
  void analyzeKeepsNoSampleOfTheIdempotencyHashes() throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            for (int i = 0; i < 20; i++) {
              insertIdempotency(admin, idempotencyRow(i % 2 == 0 ? X : Y));
            }
            try (Statement statement = admin.createStatement()) {
              statement.execute("ANALYZE public.idempotency_record");
            }
            List<String> analyzed =
                strings(
                    admin,
                    "SELECT a.attname FROM pg_catalog.pg_statistic s"
                        + " JOIN pg_catalog.pg_attribute a ON a.attrelid = s.starelid"
                        + " AND a.attnum = s.staattnum"
                        + " WHERE s.starelid = 'public.idempotency_record'::regclass ORDER BY 1");
            assertThat(analyzed).contains("status_http", "resource_id");
            assertThat(analyzed).doesNotContain("request_sha256", "idempotency_key_sha256");
          });
    }
  }

  private static Map<String, @Nullable Object> nullable(String column, @Nullable Object value) {
    Map<String, @Nullable Object> map = new LinkedHashMap<>();
    map.put(column, value);
    return map;
  }

  private static Map<String, @Nullable Object> idempotencyRow(Tenant tenant) {
    Map<String, @Nullable Object> row = new LinkedHashMap<>();
    row.put("id", IDS.next());
    row.put("organization_id", tenant.organizationId());
    row.put("account_id", tenant.accountId());
    row.put("environment", tenant.environment());
    row.put("owner_type", "account");
    row.put("owner_id", tenant.accountId());
    row.put("method", "POST");
    row.put("route", "/v1/test/{id}/cancel");
    row.put("idempotency_key_sha256", randomBytes(32));
    row.put("request_sha256", randomBytes(32));
    row.put("resource_type", "test_widget");
    row.put("resource_id", IDS.next());
    row.put("status_http", (short) 201);
    row.put("created_at", NOW);
    row.put("expires_at", NOW.plus(Duration.ofHours(24)));
    return row;
  }

  private static void insertIdempotency(Connection admin, Map<String, @Nullable Object> row)
      throws SQLException {
    EnvelopeFixtures.update(admin, idempotencyInsert(row), row.values().toArray());
  }

  /** SQLSTATE da gravação recusada; a transação continua, pelo savepoint. */
  private static String idempotencyFailure(Connection admin, Map<String, @Nullable Object> row)
      throws SQLException {
    var savepoint = admin.setSavepoint();
    try {
      EnvelopeFixtures.update(admin, idempotencyInsert(row), row.values().toArray());
      throw new AssertionError("the idempotency row was accepted");
    } catch (PSQLException e) {
      return e.getSQLState();
    } finally {
      admin.rollback(savepoint);
    }
  }

  private static String idempotencyInsert(Map<String, @Nullable Object> row) {
    return "INSERT INTO public.idempotency_record ("
        + String.join(", ", row.keySet())
        + ") VALUES ("
        + String.join(", ", java.util.Collections.nCopies(row.size(), "?"))
        + ")";
  }

  // outbox_event

  /** Colunas do outbox, na ordem do catálogo. Lista fixa. */
  private static final List<String> OUTBOX_COLUMNS =
      List.of(
          "event_id uuid not null",
          "organization_id uuid not null",
          "account_id uuid not null",
          "environment text not null",
          "envelope_id uuid not null",
          "sequence bigint not null",
          "type text not null",
          "payload jsonb not null",
          "created_at timestamp with time zone not null",
          "dispatched_at timestamp with time zone null");

  @Test
  void outboxEventHasTheFixedColumnsWithoutDefaults() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT a.attname || ' ' || pg_catalog.format_type(a.atttypid, a.atttypmod)"
                      + " || CASE WHEN a.attnotnull THEN ' not null' ELSE ' null' END"
                      + " FROM pg_catalog.pg_attribute a"
                      + " WHERE a.attrelid = 'public.outbox_event'::regclass"
                      + " AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum"))
          .containsExactlyElementsOf(OUTBOX_COLUMNS);
      assertThat(
              strings(
                  admin,
                  "SELECT a.attname FROM pg_catalog.pg_attribute a"
                      + " WHERE a.attrelid = 'public.outbox_event'::regclass"
                      + " AND a.attnum > 0 AND (a.atthasdef OR a.attidentity <> ''"
                      + " OR a.attgenerated <> '')"))
          .as("sem DEFAULT: id e instantes vêm da aplicação")
          .isEmpty();
    }
  }

  @Test
  void outboxEventIndexesAndKeysAreTheFixedDefinitions() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT pg_catalog.pg_get_indexdef(i.indexrelid) FROM pg_catalog.pg_index i"
                      + " WHERE i.indrelid = 'public.outbox_event'::regclass ORDER BY 1"))
          .containsExactly(
              "CREATE INDEX outbox_event_tenant_idx ON public.outbox_event USING btree"
                  + " (organization_id, account_id)",
              "CREATE UNIQUE INDEX outbox_event_pkey ON public.outbox_event USING btree"
                  + " (event_id)",
              "CREATE UNIQUE INDEX outbox_event_sequence_key ON public.outbox_event USING btree"
                  + " (envelope_id, sequence)");
      assertThat(
              strings(
                  admin,
                  "SELECT conname || ' ' || pg_catalog.pg_get_constraintdef(oid)"
                      + " FROM pg_catalog.pg_constraint"
                      + " WHERE conrelid = 'public.outbox_event'::regclass AND contype = 'f'"
                      + " ORDER BY 1"))
          .containsExactly(
              "outbox_event_account_fkey FOREIGN KEY (account_id, organization_id, environment)"
                  + " REFERENCES account(id, organization_id, environment)",
              "outbox_event_envelope_fkey FOREIGN KEY (envelope_id, account_id, organization_id,"
                  + " environment) REFERENCES envelope(id, account_id, organization_id,"
                  + " environment)");
    }
  }

  /**
   * Iscas do outbox, cada uma com o SQLSTATE e o nome da restrição que a recusa primeiro. O gatilho
   * da trilha roda depois de todas, e o payload acompanha os ids da linha com a isca.
   */
  static Stream<Arguments> outboxBaits() {
    String version = "23514 outbox_event_event_id_check";
    String sequence = "23514 outbox_event_sequence_check";
    String type = "23514 outbox_event_type_check";
    String payload = "23514 outbox_event_payload_check";
    return Stream.of(
        Arguments.of("event_id versão 4", Map.of("event_id", UUID.randomUUID()), version),
        Arguments.of("sequence zero", Map.of("sequence", 0L), sequence),
        Arguments.of("sequence negativa", Map.of("sequence", -1L), sequence),
        Arguments.of("tipo em maiúsculas", Map.of("type", "Envelope.created"), type),
        Arguments.of("tipo sem ação", Map.of("type", "envelope"), type),
        Arguments.of("tipo com três partes", Map.of("type", "envelope.created.now"), type),
        Arguments.of("payload que não é objeto", Map.of("payload", "[]"), payload),
        Arguments.of("payload acima do teto", Map.of(PADDING, 4100), payload),
        Arguments.of(
            "ambiente desconhecido",
            Map.of("environment", "staging"),
            "23514 outbox_event_environment_check"),
        Arguments.of(
            "conta de outra organização",
            Map.of("account_id", Y_PROD),
            "23503 outbox_event_account_fkey"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("outboxBaits")
  void outboxEventChecksRefuseTheirBaits(
      String description, Map<String, @Nullable Object> overrides, String state)
      throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            Map<String, @Nullable Object> row = outboxRow(admin);
            row.putAll(overrides);
            // O payload acompanha os ids da linha com a isca, para que a recusa seja a da isca.
            Object padding = row.remove(PADDING);
            if (!overrides.containsKey("payload")) {
              row.put("payload", outboxPayload(row, padding == null ? 0 : (Integer) padding));
            }
            assertThat(outboxRefusal(admin, row)).isEqualTo(state);
          });
    }
  }

  @Test
  void outboxEventValidRowPassesAndTheSequenceIsUniquePerEnvelope() throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            Map<String, @Nullable Object> row = outboxRow(admin);
            row.put("payload", outboxPayload(row, 3800));
            insertOutbox(admin, row);
            Map<String, @Nullable Object> twin = new LinkedHashMap<>(row);
            twin.put("event_id", IDS.next());
            twin.put("payload", outboxPayload(twin, 0));
            assertThat(outboxFailure(admin, twin)).isEqualTo("23505");
            Map<String, @Nullable Object> next = new LinkedHashMap<>(row);
            next.put("event_id", IDS.next());
            next.put("sequence", 2L);
            next.put("payload", outboxPayload(next, 0));
            insertOutbox(admin, next);
          });
    }
  }

  static Stream<Arguments> outboxPayloadIdBaits() {
    return Stream.of(
        Arguments.of("event_id", "event_id diferente da coluna"),
        Arguments.of("type", "tipo diferente da coluna"),
        Arguments.of("envelope_id", "envelope diferente da coluna"),
        Arguments.of("account_id", "conta diferente da coluna"),
        Arguments.of("event_id", "sem event_id"),
        Arguments.of("event_id", "event_id como número"));
  }

  @ParameterizedTest(name = "{1}")
  @MethodSource("outboxPayloadIdBaits")
  void outboxEventPayloadWithIdsDifferentFromTheColumnsIsRefused(String field, String description)
      throws SQLException {
    try (Connection admin = database.admin()) {
      inTransaction(
          admin,
          () -> {
            Map<String, @Nullable Object> row = outboxRow(admin);
            Map<String, @Nullable Object> ids = payloadIds(row);
            if (description.startsWith("sem ")) {
              ids.remove(field);
            } else if (description.endsWith("como número")) {
              ids.put(field, 7);
            } else {
              ids.put(field, field.equals("type") ? "envelope.completed" : IDS.next().toString());
            }
            row.put("payload", json(ids));
            assertThat(outboxRefusal(admin, row)).isEqualTo("23514 outbox_event_payload_ids_check");
            // Controle: a linha no formato do escritor passa.
            row.put("payload", outboxPayload(row, 0));
            insertOutbox(admin, row);
          });
    }
  }

  @Test
  void outboxEventWithoutItsTrailEventIsRefusedByTheTrigger() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT pg_catalog.pg_get_triggerdef(t.oid) FROM pg_catalog.pg_trigger t"
                      + " WHERE t.tgrelid = 'public.outbox_event'::regclass AND NOT t.tgisinternal"
                      + " ORDER BY 1"))
          .containsExactly(
              "CREATE TRIGGER outbox_event_has_trail AFTER INSERT ON public.outbox_event FOR EACH"
                  + " ROW EXECUTE FUNCTION outbox_event_has_trail()");
      assertThat(
              strings(
                  admin,
                  "SELECT p.prosecdef || ' ' || array_to_string(p.proconfig, ',') || ' '"
                      + " || pg_catalog.pg_get_userbyid(p.proowner)"
                      + " FROM pg_catalog.pg_proc p"
                      + " WHERE p.oid = 'public.outbox_event_has_trail()'::regprocedure"))
          .containsExactly("false search_path=pg_catalog, pg_temp app_migrator");
      inTransaction(
          admin,
          () -> {
            // O administrador também passa pelo gatilho: o envelope tem trilha só até o seq 2.
            Map<String, @Nullable Object> row = outboxRow(admin);
            row.put("sequence", 3L);
            row.put("payload", outboxPayload(row, 0));
            assertThat(outboxFailure(admin, row)).isEqualTo("OB001");
            row.put("sequence", 1L);
            row.put("type", "envelope.completed");
            row.put("payload", outboxPayload(row, 0));
            assertThat(outboxFailure(admin, row)).isEqualTo("OB001");
            row.put("type", "envelope.created");
            row.put("payload", outboxPayload(row, 0));
            insertOutbox(admin, row);
          });
    }
  }

  /** Chave das iscas que pede um payload com os ids e um campo de enchimento do tamanho dado. */
  private static final String PADDING = "payload padding";

  /**
   * Linha válida, com um envelope novo de X e a trilha dele (dois {@code envelope.created}, seq 1 e
   * 2) gravados na transação corrente.
   */
  private static Map<String, @Nullable Object> outboxRow(Connection admin) throws SQLException {
    UUID envelope = EnvelopeFixtures.envelopeRow(admin, X, NOW);
    EnvelopeFixtures.envelopeTrail(admin, X, envelope, "envelope.created", "envelope.created");
    Map<String, @Nullable Object> row = new LinkedHashMap<>();
    row.put("event_id", IDS.next());
    row.put("organization_id", X.organizationId());
    row.put("account_id", X.accountId());
    row.put("environment", X.environment());
    row.put("envelope_id", envelope);
    row.put("sequence", 1L);
    row.put("type", "envelope.created");
    row.put("created_at", NOW);
    row.put("payload", outboxPayload(row, 0));
    return row;
  }

  /** Os quatro ids do payload, com os valores das colunas da linha. */
  private static Map<String, @Nullable Object> payloadIds(Map<String, @Nullable Object> row) {
    Map<String, @Nullable Object> ids = new LinkedHashMap<>();
    ids.put("event_id", String.valueOf(row.get("event_id")));
    ids.put("type", String.valueOf(row.get("type")));
    ids.put("envelope_id", String.valueOf(row.get("envelope_id")));
    ids.put("account_id", String.valueOf(row.get("account_id")));
    return ids;
  }

  /** Payload no formato do escritor, com um campo {@code a} de enchimento quando dado. */
  private static String outboxPayload(Map<String, @Nullable Object> row, int padding) {
    Map<String, @Nullable Object> payload = payloadIds(row);
    if (padding > 0) {
      payload.put("a", "x".repeat(padding));
    }
    return json(payload);
  }

  private static String json(Map<String, @Nullable Object> fields) {
    return io.github.okeimind.shared.Jcs.canonicalString(fields);
  }

  /** SQLSTATE e nome da restrição da gravação recusada; a transação continua, pelo savepoint. */
  private static String outboxRefusal(Connection admin, Map<String, @Nullable Object> row)
      throws SQLException {
    var savepoint = admin.setSavepoint();
    try {
      EnvelopeFixtures.update(admin, outboxInsert(row), row.values().toArray());
      throw new AssertionError("the outbox row was accepted");
    } catch (PSQLException e) {
      String constraint =
          e.getServerErrorMessage() == null ? null : e.getServerErrorMessage().getConstraint();
      return e.getSQLState() + (constraint == null ? "" : " " + constraint);
    } finally {
      admin.rollback(savepoint);
    }
  }

  private static void insertOutbox(Connection admin, Map<String, @Nullable Object> row)
      throws SQLException {
    EnvelopeFixtures.update(admin, outboxInsert(row), row.values().toArray());
  }

  /** SQLSTATE da gravação recusada; a transação continua, pelo savepoint. */
  private static String outboxFailure(Connection admin, Map<String, @Nullable Object> row)
      throws SQLException {
    var savepoint = admin.setSavepoint();
    try {
      EnvelopeFixtures.update(admin, outboxInsert(row), row.values().toArray());
      throw new AssertionError("the outbox row was accepted");
    } catch (PSQLException e) {
      return e.getSQLState();
    } finally {
      admin.rollback(savepoint);
    }
  }

  private static String outboxInsert(Map<String, @Nullable Object> row) {
    List<String> values = new ArrayList<>();
    for (String column : row.keySet()) {
      values.add(column.equals("payload") ? "?::jsonb" : "?");
    }
    return "INSERT INTO public.outbox_event ("
        + String.join(", ", row.keySet())
        + ") VALUES ("
        + String.join(", ", values)
        + ")";
  }
}
