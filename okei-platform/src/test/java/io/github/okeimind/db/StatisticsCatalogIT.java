package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.UuidV7Generator;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Regra de estatísticas do planejador no banco principal: toda coluna secreta, pseudonimizada ou
 * com dado pessoal tem {@code SET STATISTICS 0}, e o {@code ANALYZE} não guarda amostra dela. Como
 * cada papel de runtime, {@code pg_stats} não mostra nenhuma linha das tabelas de tenant, porque a
 * visão esconde tabela com RLS ativa para quem consulta; uma tabela sem RLS é o controle, para uma
 * troca de versão do PostgreSQL que tire esse filtro aparecer aqui.
 */
@Testcontainers
class StatisticsCatalogIT {

  /**
   * Colunas da regra no banco principal, como {@code tabela.coluna} no schema {@code public}. Lista
   * fixa, nunca derivada da migração: quem cria coluna da regra acrescenta a linha aqui.
   */
  static final List<String> RULE_COLUMNS =
      List.of(
          "api_credential.secret_sha256",
          "audit_event.payload",
          "document.name",
          "envelope.cancel_reason",
          "envelope.external_reference",
          "idempotency_record.idempotency_key_sha256",
          "idempotency_record.request_sha256",
          "job.lease_token",
          "notification.masked_destination",
          "notification.provider_message_id",
          "operator.display_name",
          "outbox_event.payload",
          "rate_limit_bucket.key_hmac",
          "signer.email_enc",
          "signer.email_masked",
          "signer.external_reference",
          "signer.name_enc",
          "signer.phone_enc",
          "signer.phone_masked",
          "signing_link.token_sha256",
          "signing_session.session_sha256");

  /** Coluna da lista que a isca devolve à estatística padrão. */
  private static final String BAIT_COLUMN = "api_credential.secret_sha256";

  /**
   * Nomes de coluna que indicam a regra: segredo, hash de token, de sessão ou de segredo, HMAC,
   * coluna cifrada, mascarada, chave embrulhada, referência a PFX e os campos pessoais nomeados.
   */
  private static final String RULE_NAME_PATTERN =
      "(secret|_sha256$|hmac|_enc$|masked|token|session|wrapped|pfx|^external_reference$"
          + "|^cancel_reason$)";

  /** Colunas da regra que não seguem um nome da lista acima. */
  private static final List<String> RULE_COLUMNS_BY_NAME =
      List.of(
          "audit_event.payload",
          "document.name",
          "notification.provider_message_id",
          "operator.display_name",
          "outbox_event.payload");

  /** Colunas com nome da regra que não são da regra, cada uma com o motivo. */
  private static final Map<String, String> NAMES_OUTSIDE_THE_RULE =
      Map.of(
          "audit_checkpoint.tsa_token",
          "carimbo do tempo devolvido pela TSA sobre um hash; público, sem segredo nem dado pessoal",
          // Hash dos atributos assinados: quem tem os bytes já conhece o conteúdo, e ele não
          // aparece na validação pública. Não é segredo, pseudônimo nem dado pessoal.
          "document.dtbs_sha256",
          "hash dos atributos assinados; sem segredo, pseudônimo nem dado pessoal",
          // Referência opaca à chave do signatário no keystore, um UUID sem significado.
          "signer.key_ref",
          "UUID opaco da chave no keystore; sem segredo, pseudônimo nem dado pessoal");

  private static final List<String> RUNTIME_ROLES =
      List.of("app_api", "app_worker", "app_seal", "app_validator");

  /** Versão da migração que aplica a regra às colunas que já existiam. */
  private static final String RULE_MIGRATION = "11";

  private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;

  @BeforeAll
  static void migrateAndFill() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin()) {
      fill(admin);
      execute(admin, "ANALYZE");
    }
  }

  /** Linhas em todas as tabelas de tenant e nas colunas da regra, gravadas pelo administrador. */
  private static void fill(Connection admin) throws SQLException {
    for (int i = 0; i < 3; i++) {
      UUID organization = UUID.randomUUID();
      UUID account = UUID.randomUUID();
      TenantFixtures.createOrganization(admin, organization, "Organization " + i, NOW);
      TenantFixtures.createAccount(admin, account, organization, "production", "Account " + i, NOW);
      for (int j = 0; j < 4; j++) {
        CredentialFixtures.create(
            admin, CredentialFixtures.Spec.of(organization, account, "production", NOW));
        runningJob(admin, organization, account);
      }
      UUID envelope = envelope(admin, organization, account);
      if (hasTable(admin, "notification")) {
        notification(admin, envelope);
      }
      if (hasTable(admin, "audit_event")) {
        trail(admin, organization, account, envelope);
      }
      if (hasTable(admin, "outbox_event")) {
        outbox(admin, organization, account, envelope);
      }
      if (hasTable(admin, "idempotency_record")) {
        idempotencyRecord(admin, organization, account);
      }
    }
    if (hasTable(admin, "operator")) {
      operators(admin);
    }
  }

  /**
   * Operadores com nomes distintos, gravados pelo administrador: a tabela não tem RLS. O primeiro
   * fica sem criador e é o criador dos outros, porque só um operador pode ficar sem.
   */
  private static void operators(Connection admin) throws SQLException {
    UUID first = UUID.randomUUID();
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.operator (id, display_name, created_at, created_by)"
                + " VALUES (?, ?, ?, ?)")) {
      for (int i = 0; i < 20; i++) {
        statement.setObject(1, i == 0 ? first : UUID.randomUUID());
        statement.setString(2, "Operadora de teste " + i);
        statement.setObject(3, OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC));
        statement.setObject(4, i == 0 ? null : first);
        statement.addBatch();
      }
      statement.executeBatch();
    }
  }

  /** Um registro de idempotência da conta, com os dois hashes da regra. */
  private static void idempotencyRecord(Connection admin, UUID organization, UUID account)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.idempotency_record (id, organization_id, account_id, environment,"
                + " owner_type, owner_id, method, route, idempotency_key_sha256, request_sha256,"
                + " resource_type, resource_id, status_http, created_at, expires_at)"
                + " VALUES (?, ?, ?, 'production', 'account', ?, 'POST', '/v1/test', ?, ?,"
                + " 'test_resource', ?, 201, ?, ?)")) {
      statement.setObject(1, UUID.randomUUID());
      statement.setObject(2, organization);
      statement.setObject(3, account);
      statement.setObject(4, account);
      statement.setBytes(5, sha256(UUID.randomUUID().toString()));
      statement.setBytes(6, sha256(UUID.randomUUID().toString()));
      statement.setObject(7, UUID.randomUUID());
      statement.setObject(8, OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC));
      statement.setObject(9, OffsetDateTime.ofInstant(NOW.plusSeconds(86_400), ZoneOffset.UTC));
      statement.executeUpdate();
    }
  }

  private static byte[] sha256(String text) {
    try {
      return java.security.MessageDigest.getInstance("SHA-256")
          .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void runningJob(Connection admin, UUID organization, UUID account)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.job (id, organization_id, account_id, environment, type, status,"
                + " attempts, max_attempts, run_at, lease_until, lease_token, created_at)"
                + " VALUES (?, ?, ?, 'production', 'test.stats', 'running', 1, 3, now(),"
                + " now() + interval '1 hour', ?, now())")) {
      statement.setObject(1, UUID.randomUUID());
      statement.setObject(2, organization);
      statement.setObject(3, account);
      statement.setObject(4, UUID.randomUUID());
      statement.executeUpdate();
    }
  }

  /**
   * Uma linha em cada tabela do envelope, numa transação só, como o gatilho de conteúdo exige, com
   * relógio fixo.
   */
  private static UUID envelope(Connection admin, UUID organization, UUID account)
      throws SQLException {
    admin.setAutoCommit(false);
    try {
      EnvelopeFixtures.Ids ids =
          EnvelopeFixtures.insertAll(
              admin,
              new UuidV7Generator(Clock.fixed(NOW, ZoneOffset.UTC)),
              EnvelopeFixtures.storageLocation(admin, "production"),
              new EnvelopeFixtures.Tenant(organization, account, "production"),
              NOW);
      admin.commit();
      return ids.envelope();
    } catch (SQLException e) {
      admin.rollback();
      throw e;
    } finally {
      admin.setAutoCommit(true);
    }
  }

  /** Cabeça e um evento com payload, pelo administrador, que passa pelos gatilhos. */
  private static void trail(Connection admin, UUID organization, UUID account, UUID envelope)
      throws SQLException {
    String hash = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    try (PreparedStatement head =
            admin.prepareStatement(
                "INSERT INTO public.audit_chain (environment, scope_type, scope_id,"
                    + " organization_id, account_id) VALUES ('production', 'envelope', ?, ?, ?)");
        PreparedStatement event =
            admin.prepareStatement(
                "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
                    + " organization_id, account_id, prev_hash, hash, event_type, occurred_at,"
                    + " actor_type, actor_id, payload) VALUES ('production', 'envelope', ?, 1, ?,"
                    + " ?, NULL, ?, 'signer.signed', now(), 'operator', ?, ?::jsonb)");
        PreparedStatement advance =
            admin.prepareStatement(
                "UPDATE public.audit_chain SET last_seq = 1, last_hash = ? WHERE scope_id = ?")) {
      admin.setAutoCommit(false);
      head.setObject(1, envelope);
      head.setObject(2, organization);
      head.setObject(3, account);
      head.executeUpdate();
      event.setObject(1, envelope);
      event.setObject(2, organization);
      event.setObject(3, account);
      event.setString(4, hash);
      event.setString(5, UUID.randomUUID().toString());
      event.setString(6, "{\"ip_hmac\": \"" + hash + "\"}");
      event.executeUpdate();
      advance.setString(1, hash);
      advance.setObject(2, envelope);
      advance.executeUpdate();
      admin.commit();
    } finally {
      admin.setAutoCommit(true);
    }
  }

  /**
   * Um evento de outbox do envelope, com destino mascarado no payload, sobre o evento de trilha de
   * seq 1 que {@link #trail} grava antes.
   */
  private static void outbox(Connection admin, UUID organization, UUID account, UUID envelope)
      throws SQLException {
    UuidV7Generator ids = new UuidV7Generator(Clock.fixed(NOW, ZoneOffset.UTC));
    UUID eventId = ids.next();
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.outbox_event (event_id, organization_id, account_id, environment,"
                + " envelope_id, sequence, type, payload, created_at)"
                + " VALUES (?, ?, ?, 'production', ?, 1, 'signer.signed', ?::jsonb, now())")) {
      statement.setObject(1, eventId);
      statement.setObject(2, organization);
      statement.setObject(3, account);
      statement.setObject(4, envelope);
      statement.setString(
          5,
          "{\"event_id\": \""
              + eventId
              + "\", \"type\": \"signer.signed\", \"envelope_id\": \""
              + envelope
              + "\", \"account_id\": \""
              + account
              + "\", \"channel\": \"email\", \"masked_destination\": \"c***@example.com\"}");
      statement.executeUpdate();
    }
  }

  /** Uma notificação enviada ao signatário do envelope, com destino e identificador distintos. */
  private static void notification(Connection admin, UUID envelope) throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.notification (id, organization_id, account_id, environment,"
                + " signer_id, channel, type, masked_destination, status, provider,"
                + " provider_message_id, status_at)"
                + " SELECT ?, organization_id, account_id, environment, id, 'email', 'otp', ?,"
                + " 'sent', 'local_sink', ?, now() FROM public.signer WHERE envelope_id = ?")) {
      UUID id = UUID.randomUUID();
      statement.setObject(1, id);
      statement.setString(2, id.toString().charAt(0) + "***@***.com");
      statement.setString(3, id.toString());
      statement.setObject(4, envelope);
      assertThat(statement.executeUpdate()).isEqualTo(1);
    }
  }

  // Lista fixa

  /** Colunas da lista com estatística diferente de 0, ou ausentes do catálogo. */
  static List<String> listedColumnsWithStatistics(Connection connection, List<String> listed)
      throws SQLException {
    List<String> wrong = new ArrayList<>();
    for (String column : listed) {
      String[] parts = column.split("\\.");
      try (PreparedStatement statement =
          connection.prepareStatement(
              "SELECT coalesce(a.attstattarget, -1) FROM pg_catalog.pg_attribute a"
                  + " WHERE a.attrelid = to_regclass('public.' || ?) AND a.attname = ?"
                  + " AND NOT a.attisdropped")) {
        statement.setString(1, parts[0]);
        statement.setString(2, parts[1]);
        try (ResultSet result = statement.executeQuery()) {
          if (!result.next() || result.getInt(1) != 0) {
            wrong.add(column);
          }
        }
      }
    }
    return wrong;
  }

  /** Colunas do schema public com estatística 0. */
  static List<String> columnsWithStatisticsZero(Connection connection) throws SQLException {
    return strings(
        connection,
        """
        SELECT c.relname || '.' || a.attname
          FROM pg_catalog.pg_attribute a
          JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
          JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')
           AND a.attnum > 0 AND NOT a.attisdropped AND a.attstattarget = 0
         ORDER BY 1
        """);
  }

  /** Colunas com nome da regra, ou nomeadas na regra, fora da lista e sem motivo registrado. */
  static List<String> ruleNamedColumnsOutsideTheList(Connection connection, List<String> listed)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            """
            SELECT c.relname || '.' || a.attname
              FROM pg_catalog.pg_attribute a
              JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
             WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')
               AND a.attnum > 0 AND NOT a.attisdropped
               AND (a.attname ~ ? OR c.relname || '.' || a.attname = ANY (?))
               AND NOT (c.relname || '.' || a.attname = ANY (?))
             ORDER BY 1
            """)) {
      List<String> known = new ArrayList<>(listed);
      known.addAll(NAMES_OUTSIDE_THE_RULE.keySet());
      statement.setString(1, RULE_NAME_PATTERN);
      statement.setArray(2, connection.createArrayOf("text", RULE_COLUMNS_BY_NAME.toArray()));
      statement.setArray(3, connection.createArrayOf("text", known.toArray()));
      return strings(statement);
    }
  }

  @Test
  void everyListedColumnHasStatisticsZero() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(listedColumnsWithStatistics(admin, RULE_COLUMNS)).isEmpty();
    }
  }

  @Test
  void theListIsExactlyTheColumnsWithStatisticsZero() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(columnsWithStatisticsZero(admin))
          .containsExactlyInAnyOrderElementsOf(RULE_COLUMNS);
    }
  }

  @Test
  void noColumnNamedLikeTheRuleIsOutsideTheList() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(ruleNamedColumnsOutsideTheList(admin, RULE_COLUMNS)).isEmpty();
    }
  }

  /**
   * Iscas, numa transação desfeita: uma coluna da lista com a estatística de volta ao padrão, e uma
   * coluna nova com nome da regra sem estatística 0. Controle: a lista certa passa.
   */
  @Test
  void catalogChecksPointToEachBait() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        assertThat(listedColumnsWithStatistics(admin, RULE_COLUMNS)).isEmpty();
        String[] bait = BAIT_COLUMN.split("\\.");
        statement.execute(
            "ALTER TABLE public."
                + bait[0]
                + " ALTER COLUMN "
                + bait[1]
                + " SET STATISTICS DEFAULT");
        statement.execute("CREATE TABLE public.bait_signer (id uuid, phone_masked text)");

        List<String> withoutTheBait =
            RULE_COLUMNS.stream().filter(column -> !column.equals(BAIT_COLUMN)).toList();
        assertThat(listedColumnsWithStatistics(admin, RULE_COLUMNS)).containsExactly(BAIT_COLUMN);
        assertThat(columnsWithStatisticsZero(admin))
            .containsExactlyInAnyOrderElementsOf(withoutTheBait);
        assertThat(ruleNamedColumnsOutsideTheList(admin, RULE_COLUMNS))
            .containsExactly("bait_signer.phone_masked");
        // A coluna tirada da lista, com a estatística no padrão, é vista pelo nome.
        assertThat(ruleNamedColumnsOutsideTheList(admin, withoutTheBait))
            .containsExactlyInAnyOrder(BAIT_COLUMN, "bait_signer.phone_masked");
      } finally {
        admin.rollback();
      }
    }
  }

  // Amostras

  @Test
  void afterAnalyzeNoListedColumnHasASampleInPgStats() throws SQLException {
    try (Connection admin = database.admin()) {
      execute(admin, "ANALYZE");
      assertThat(sampledColumns(admin, RULE_COLUMNS)).isEmpty();
      // Controle: outra coluna das mesmas tabelas tem amostra.
      assertThat(
              sampledColumns(
                  admin, List.of("api_credential.key_id", "audit_event.hash", "job.type")))
          .containsExactly("api_credential.key_id", "audit_event.hash", "job.type");
    }
  }

  /**
   * Limpeza do que já existia: até a versão anterior à regra, o {@code ANALYZE} guarda amostra do
   * hash do segredo e do token de lease; a migração da regra as apaga, e o {@code ANALYZE} seguinte
   * não as recria.
   */
  @Test
  void ruleMigrationClearsTheSamplesThatAlreadyExisted() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("CREATE DATABASE okei_statistics");
    }
    String url = MigratedPostgres.jdbcUrlOf(POSTGRES, "okei_statistics");
    flyway(url).target(versionBeforeTheRule(url)).load().migrate();
    List<String> cleared = List.of("api_credential.secret_sha256", "job.lease_token");
    try (Connection probe =
        DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword())) {
      fill(probe);
      execute(probe, "ANALYZE");
      assertThat(sampledColumns(probe, cleared)).containsExactlyElementsOf(cleared);

      flyway(url).load().migrate();
      assertThat(sampledColumns(probe, cleared)).isEmpty();
      execute(probe, "ANALYZE");
      assertThat(sampledColumns(probe, cleared)).isEmpty();
    }
  }

  // Filtro de RLS do pg_stats

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal", "app_validator", "app_ops"})
  void runtimeRoleSeesNoTenantTableInPgStats(String role) throws SQLException {
    List<String> tenantTables =
        RlsCatalogIT.TENANT_TABLES.keySet().stream()
            .map(name -> name.substring("public.".length()))
            .sorted()
            .toList();
    try (Connection admin = database.admin()) {
      execute(admin, "ANALYZE");
      assertThat(statisticsTables(admin, tenantTables))
          .as("the administrator sees the statistics of every tenant table")
          .containsExactlyElementsOf(tenantTables);
      execute(admin, "CREATE SCHEMA IF NOT EXISTS stats_probe");
      execute(admin, "CREATE TABLE IF NOT EXISTS stats_probe.plain (value text)");
      execute(admin, "INSERT INTO stats_probe.plain SELECT 'v' || g FROM generate_series(1, 50) g");
      execute(admin, "ANALYZE stats_probe.plain");
      execute(admin, "GRANT USAGE ON SCHEMA stats_probe TO " + role);
      execute(admin, "GRANT SELECT ON stats_probe.plain TO " + role);
    }
    try (Connection connection = database.connectAs(role)) {
      assertThat(statisticsTables(connection, tenantTables)).isEmpty();
      assertThat(
              count(
                  connection,
                  "SELECT count(*) FROM pg_stats WHERE schemaname = 'stats_probe'"
                      + " AND tablename = 'plain'"))
          .as("control: a table without row level security shows its statistics")
          .isPositive();
    } finally {
      try (Connection admin = database.admin()) {
        execute(admin, "REVOKE ALL ON stats_probe.plain FROM " + role);
        execute(admin, "REVOKE ALL ON SCHEMA stats_probe FROM " + role);
      }
    }
  }

  /**
   * O nome de exibição do operador fica numa tabela sem RLS que o {@code app_ops} lê inteira: sem a
   * estatística 0, {@code pg_stats} mostraria os nomes. Com operadores gravados e {@code ANALYZE},
   * nem o {@code app_ops} nem o administrador veem a coluna; o estado, da mesma tabela, aparece
   * para os dois, como controle.
   */
  @Test
  void operatorDisplayNameHasNoSampleForTheOpsRoleNorForTheAdministrator() throws SQLException {
    List<String> name = List.of("operator.display_name");
    List<String> control = List.of("operator.status");
    try (Connection admin = database.admin()) {
      execute(admin, "ANALYZE public.operator");
      assertThat(sampledColumns(admin, name)).isEmpty();
      assertThat(sampledColumns(admin, control)).containsExactlyElementsOf(control);
    }
    try (Connection ops = database.connectAs("app_ops")) {
      assertThat(sampledColumns(ops, name)).isEmpty();
      assertThat(sampledColumns(ops, control)).containsExactlyElementsOf(control);
    }
  }

  // Apoio

  private static FluentConfiguration flyway(String url) {
    return Flyway.configure()
        .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration");
  }

  /** A maior versão de migração anterior à da regra, entre as que existem no classpath. */
  private static String versionBeforeTheRule(String url) {
    MigrationVersion rule = MigrationVersion.fromVersion(RULE_MIGRATION);
    return Arrays.stream(flyway(url).load().info().all())
        .map(MigrationInfo::getVersion)
        .filter(version -> version != null && version.compareTo(rule) < 0)
        .max(MigrationVersion::compareTo)
        .orElseThrow()
        .getVersion();
  }

  private static boolean hasTable(Connection connection, String table) throws SQLException {
    return count(
            connection,
            "SELECT count(*) FROM pg_class WHERE oid = to_regclass('public." + table + "')")
        > 0;
  }

  /** Colunas da lista com linha em {@code pg_stats} para quem consulta. */
  private static List<String> sampledColumns(Connection connection, List<String> columns)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT tablename || '.' || attname FROM pg_stats WHERE schemaname = 'public'"
                + " AND tablename || '.' || attname = ANY (?) ORDER BY 1")) {
      statement.setArray(1, connection.createArrayOf("text", columns.toArray()));
      return strings(statement);
    }
  }

  /** Tabelas da lista com alguma linha em {@code pg_stats} para quem consulta. */
  private static List<String> statisticsTables(Connection connection, List<String> tables)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT DISTINCT tablename::text FROM pg_stats WHERE schemaname = 'public'"
                + " AND tablename = ANY (?) ORDER BY 1")) {
      statement.setArray(1, connection.createArrayOf("text", tables.toArray()));
      return strings(statement);
    }
  }

  private static long count(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getLong(1);
    }
  }

  private static void execute(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static List<String> strings(Connection connection, String sql) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      return strings(statement);
    }
  }

  private static List<String> strings(PreparedStatement statement) throws SQLException {
    List<String> values = new ArrayList<>();
    try (ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }
}
