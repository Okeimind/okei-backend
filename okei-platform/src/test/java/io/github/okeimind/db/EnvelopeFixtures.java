package io.github.okeimind.db;

import io.github.okeimind.envelopes.internal.EnvelopeRepository;
import io.github.okeimind.envelopes.internal.EnvelopeRows;
import io.github.okeimind.envelopes.internal.SigningLinkRepository;
import io.github.okeimind.files.internal.FileRepository;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Linhas das sete tabelas do envelope para os testes de banco. Os valores nascem por código a cada
 * execução: ids UUIDv7, hashes e textos cifrados aleatórios, contato mascarado de domínio {@code
 * example.com}. As linhas são gravadas por SQL direto, com a conexão que o teste passar (o
 * administrador ou um papel de runtime com contexto aberto), ou pelo caminho real: os repositórios
 * do módulo numa aplicação Spring conectada como {@code app_api}, dentro do {@code TenantContext}.
 */
public final class EnvelopeFixtures {

  static final String PRODUCTION = "production";
  static final String SANDBOX = "sandbox";

  /** Tabelas na ordem de gravação: cada uma referencia só as anteriores. */
  static final List<String> TABLES =
      List.of(
          "file",
          "envelope",
          "document",
          "signer",
          "signature_field",
          "signing_link",
          "signing_session");

  private static final Set<String> JSONB_COLUMNS = Set.of("required_evidence", "notifications");
  private static final SecureRandom RANDOM = new SecureRandom();

  private EnvelopeFixtures() {}

  /** Trio de tenant de uma conta. */
  public record Tenant(UUID organizationId, UUID accountId, String environment) {

    EnvelopeRows.Tenant rows() {
      return new EnvelopeRows.Tenant(organizationId, accountId, environment);
    }

    TenantScope scope() {
      return TenantScope.account(environment, organizationId, accountId);
    }
  }

  /** Ids de um envelope com uma linha em cada tabela. */
  public record Ids(
      UUID storageLocation,
      UUID file,
      UUID envelope,
      UUID document,
      UUID signer,
      UUID field,
      UUID link,
      UUID session) {

    UUID of(String table) {
      return switch (table) {
        case "file" -> file;
        case "envelope" -> envelope;
        case "document" -> document;
        case "signer" -> signer;
        case "signature_field" -> field;
        case "signing_link" -> link;
        case "signing_session" -> session;
        default -> throw new IllegalArgumentException(table);
      };
    }
  }

  static Ids newIds(UuidV7Generator ids, UUID storageLocation) {
    return new Ids(
        storageLocation,
        ids.next(),
        ids.next(),
        ids.next(),
        ids.next(),
        ids.next(),
        ids.next(),
        ids.next());
  }

  /** Rota de storage de documentos do ambiente, gravada pelo administrador se ainda não existe. */
  static UUID storageLocation(Connection admin, String environment) throws SQLException {
    try (PreparedStatement select =
        admin.prepareStatement(
            "SELECT id FROM public.storage_location"
                + " WHERE environment = ? AND data_class = 'documents'")) {
      select.setString(1, environment);
      try (ResultSet result = select.executeQuery()) {
        if (result.next()) {
          return result.getObject(1, UUID.class);
        }
      }
    }
    UUID id = UUID.randomUUID();
    try (PreparedStatement insert =
        admin.prepareStatement(
            "INSERT INTO public.storage_location (id, provider, endpoint, region, bucket,"
                + " environment, data_class) VALUES (?, 'test', 'http://localhost:9', 'local', ?,"
                + " ?, 'documents')")) {
      insert.setObject(1, id);
      insert.setString(2, "documents-" + environment);
      insert.setString(3, environment);
      insert.executeUpdate();
    }
    return id;
  }

  // Valores padrão de cada tabela, com as colunas que a criação grava.

  static Map<String, @Nullable Object> defaults(String table, Ids ids, Tenant tenant, Instant now) {
    Map<String, @Nullable Object> row = new LinkedHashMap<>();
    row.put("id", ids.of(table));
    switch (table) {
      case "file" -> {
        tenant(row, tenant);
        row.put("storage_location_id", ids.storageLocation());
        row.put("storage_key", "documents/" + ids.file() + "/original.pdf");
        row.put("declared_size_bytes", 1024L);
        row.put("status", "awaiting_upload");
        row.put("created_at", now);
        row.put("expires_at", now.plus(Duration.ofDays(7)));
      }
      case "envelope" -> {
        tenant(row, tenant);
        row.put("external_reference", "ref-" + ids.envelope());
        row.put("signing_order", "parallel");
        row.put("deadline_at", now.plus(Duration.ofDays(30)));
        row.put("allows_refusal", true);
        row.put("otp_moment", "before_content");
        row.put("status", "in_progress");
        row.put("created_at", now);
        row.put("status_changed_at", now);
        row.put("version", 1);
      }
      case "document" -> {
        row.put("envelope_id", ids.envelope());
        tenant(row, tenant);
        row.put("position", 0);
        row.put("name", "document-" + ids.document() + ".pdf");
        row.put("file_id", ids.file());
        row.put("sha256_original", randomBytes(32));
        row.put("storage_key_original", "documents/" + ids.file() + "/original.pdf");
        row.put("status", "pending");
      }
      case "signer" -> {
        row.put("envelope_id", ids.envelope());
        tenant(row, tenant);
        row.put("external_reference", "signer-" + ids.signer());
        row.put("role", "party");
        row.put("signing_position", 1);
        row.put("status", "pending");
        row.put("required_evidence", "[]");
        row.put("otp_required", true);
        row.put("notifications", "{}");
        row.put("key_ref", UUID.randomUUID());
        row.put("name_enc", ciphertext());
        row.put("email_enc", ciphertext());
        row.put("phone_enc", ciphertext());
        row.put("email_masked", "s***@***.com");
        row.put("phone_masked", "+***********12");
        row.put("created_at", now);
      }
      case "signature_field" -> {
        row.put("document_id", ids.document());
        row.put("signer_id", ids.signer());
        tenant(row, tenant);
        row.put("page", 1);
        row.put("x", 100.0);
        row.put("y", 200.0);
        row.put("width", 150.0);
        row.put("height", 50.0);
      }
      case "signing_link" -> {
        row.put("signer_id", ids.signer());
        tenant(row, tenant);
        row.put("token_sha256", randomBytes(32));
        row.put("origin", "creation");
        row.put("status", "active");
        row.put("created_at", now);
      }
      case "signing_session" -> {
        row.put("signing_link_id", ids.link());
        tenant(row, tenant);
        row.put("session_sha256", randomBytes(32));
        row.put("expires_at", now.plus(Duration.ofHours(2)));
        row.put("created_at", now);
      }
      default -> throw new IllegalArgumentException(table);
    }
    return row;
  }

  private static void tenant(Map<String, @Nullable Object> row, Tenant tenant) {
    row.put("organization_id", tenant.organizationId());
    row.put("account_id", tenant.accountId());
    row.put("environment", tenant.environment());
  }

  /** Grava as sete linhas na transação corrente da conexão, na ordem de {@link #TABLES}. */
  static Ids insertAll(
      Connection connection, UuidV7Generator ids, UUID location, Tenant tenant, Instant now)
      throws SQLException {
    Ids created = newIds(ids, location);
    for (String table : TABLES) {
      insert(connection, table, defaults(table, created, tenant, now));
    }
    return created;
  }

  /**
   * Grava só a linha de {@code envelope} na conexão recebida, com relógio fixo, e devolve o id.
   * Serve aos testes que precisam do envelope sem o conteúdo, como a cabeça da trilha do envelope.
   */
  public static UUID envelopeRow(Connection connection, Tenant tenant, Instant now)
      throws SQLException {
    Ids created = newIds(new UuidV7Generator(Clock.fixed(now, ZoneOffset.UTC)), UUID.randomUUID());
    insert(connection, "envelope", defaults("envelope", created, tenant, now));
    return created.envelope();
  }

  /**
   * Grava o envelope com um documento e o arquivo dele na transação corrente do administrador, e
   * devolve o id do envelope. O signatário fica com quem chama.
   */
  public static UUID envelopeWithDocument(Connection admin, Tenant tenant, Instant now)
      throws SQLException {
    Ids created =
        newIds(
            new UuidV7Generator(Clock.fixed(now, ZoneOffset.UTC)),
            storageLocation(admin, tenant.environment()));
    for (String table : List.of("file", "envelope", "document")) {
      insert(admin, table, defaults(table, created, tenant, now));
    }
    return created.envelope();
  }

  /** Grava um envelope com um signatário na conexão do administrador e devolve o id dele. */
  public static UUID signerRow(Connection admin, Tenant tenant, Instant now) throws SQLException {
    Ids created =
        newIds(
            new UuidV7Generator(Clock.fixed(now, ZoneOffset.UTC)),
            storageLocation(admin, tenant.environment()));
    // O conteúdo só entra na transação que criou o envelope.
    admin.setAutoCommit(false);
    try {
      for (String table : List.of("file", "envelope", "document", "signer")) {
        insert(admin, table, defaults(table, created, tenant, now));
      }
      admin.commit();
    } finally {
      admin.rollback();
      admin.setAutoCommit(true);
    }
    return created.signer();
  }

  /** {@code INSERT} com as colunas do mapa. */
  static int insert(Connection connection, String table, Map<String, @Nullable Object> columns)
      throws SQLException {
    List<String> names = new ArrayList<>(columns.keySet());
    List<String> placeholders = new ArrayList<>();
    for (String name : names) {
      placeholders.add(JSONB_COLUMNS.contains(name) ? "?::jsonb" : "?");
    }
    String sql =
        "INSERT INTO public."
            + table
            + " ("
            + String.join(", ", names)
            + ") VALUES ("
            + String.join(", ", placeholders)
            + ")";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      int index = 1;
      for (String name : names) {
        bind(statement, index++, columns.get(name));
      }
      return statement.executeUpdate();
    }
  }

  static void bind(PreparedStatement statement, int index, @Nullable Object value)
      throws SQLException {
    switch (value) {
      case null -> statement.setNull(index, Types.NULL);
      case Instant instant ->
          statement.setObject(index, OffsetDateTime.ofInstant(instant, ZoneOffset.UTC));
      case byte[] bytes -> statement.setBytes(index, bytes);
      default -> statement.setObject(index, value);
    }
  }

  static void openContext(
      Connection connection,
      @Nullable String scope,
      @Nullable String environment,
      @Nullable UUID organizationId,
      @Nullable UUID accountId)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT open_tenant_context(?, ?, ?, ?)")) {
      statement.setString(1, scope);
      statement.setString(2, environment);
      statement.setObject(3, organizationId, Types.OTHER);
      statement.setObject(4, accountId, Types.OTHER);
      statement.execute();
    }
  }

  static void openAccount(Connection connection, Tenant tenant) throws SQLException {
    openContext(
        connection, "account", tenant.environment(), tenant.organizationId(), tenant.accountId());
  }

  static List<String> strings(Connection connection, String sql, Object... parameters)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < parameters.length; i++) {
        bind(statement, i + 1, parameters[i]);
      }
      List<String> values = new ArrayList<>();
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          values.add(result.getString(1));
        }
      }
      return values;
    }
  }

  static int update(Connection connection, String sql, Object... parameters) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < parameters.length; i++) {
        bind(statement, i + 1, parameters[i]);
      }
      return statement.executeUpdate();
    }
  }

  /** SQLSTATE do comando, ou {@code ok} quando ele passa. */
  static String sqlState(SqlCall call) {
    try {
      call.run();
      return "ok";
    } catch (SQLException e) {
      return e.getSQLState();
    }
  }

  /** Comando SQL do teste. */
  @FunctionalInterface
  interface SqlCall {
    void run() throws SQLException;
  }

  /** Texto cifrado de teste: versão 1, nonce, 16 bytes de conteúdo e tag, aleatórios. */
  static byte[] ciphertext() {
    byte[] bytes = randomBytes(45);
    bytes[0] = 1;
    return bytes;
  }

  static byte[] randomBytes(int length) {
    byte[] bytes = new byte[length];
    RANDOM.nextBytes(bytes);
    return bytes;
  }

  static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  // Trilha e outbox

  /**
   * Cabeça da trilha do envelope e um evento por tipo dado, com {@code seq} de 1 em diante, pelo
   * administrador e pelos gatilhos da trilha. Roda na transação corrente da conexão; a cobertura da
   * cabeça é conferida no {@code COMMIT}. O outbox só aceita linha com o evento de trilha do mesmo
   * {@code seq} e tipo.
   */
  static void envelopeTrail(Connection admin, Tenant tenant, UUID envelope, String... types)
      throws SQLException {
    update(
        admin,
        "INSERT INTO public.audit_chain (environment, scope_type, scope_id, organization_id,"
            + " account_id) VALUES (?, 'envelope', ?, ?, ?)",
        tenant.environment(),
        envelope,
        tenant.organizationId(),
        tenant.accountId());
    @Nullable String previous = null;
    long seq = 0;
    for (String type : types) {
      seq++;
      String hash = hex(randomBytes(32));
      try (PreparedStatement event =
          admin.prepareStatement(
              "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
                  + " organization_id, account_id, prev_hash, hash, event_type, occurred_at,"
                  + " actor_type, actor_id, payload) VALUES (?, 'envelope', ?, ?, ?, ?, ?, ?,"
                  + " ?, now(), 'platform', 'test', '{}'::jsonb)")) {
        bind(event, 1, tenant.environment());
        bind(event, 2, envelope);
        bind(event, 3, seq);
        bind(event, 4, tenant.organizationId());
        bind(event, 5, tenant.accountId());
        bind(event, 6, previous);
        bind(event, 7, hash);
        bind(event, 8, type);
        event.executeUpdate();
      }
      update(
          admin,
          "UPDATE public.audit_chain SET last_seq = ?, last_hash = ? WHERE environment = ?"
              + " AND scope_type = 'envelope' AND scope_id = ?",
          seq,
          hash,
          tenant.environment(),
          envelope);
      previous = hash;
    }
  }

  /**
   * Payload de outbox só com os ids, iguais às colunas da linha, como a restrição de coerência do
   * banco exige.
   */
  static String outboxPayload(UUID eventId, String type, UUID envelopeId, UUID accountId) {
    return "{\"event_id\": \""
        + eventId
        + "\", \"type\": \""
        + type
        + "\", \"envelope_id\": \""
        + envelopeId
        + "\", \"account_id\": \""
        + accountId
        + "\"}";
  }

  // Caminho real

  /** Aplicação Spring conectada como {@code app_api}, com os repositórios do módulo. */
  record RealPath(
      ConfigurableApplicationContext context,
      TenantContext tenants,
      EnvelopeRepository envelopes,
      SigningLinkRepository links,
      FileRepository files)
      implements AutoCloseable {

    static RealPath start(PostgreSQLContainer postgres, MigratedPostgres database, Clock clock)
        throws SQLException {
      List<String> arguments =
          List.of(
              "--spring.autoconfigure.exclude=",
              "--spring.flyway.enabled=false",
              "--spring.datasource.url=" + postgres.getJdbcUrl(),
              "--spring.datasource.username=app_api",
              "--spring.datasource.password=" + database.passwordOf("app_api"),
              "--spring.datasource.hikari.maximum-pool-size=2");
      ConfigurableApplicationContext context =
          new SpringApplicationBuilder(EnvelopeApplication.class)
              .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
              .web(WebApplicationType.NONE)
              .bannerMode(Banner.Mode.OFF)
              .initializers(applicationContext ->
                  applicationContext.getBeanFactory().registerSingleton("clock", clock))
              .run(arguments.toArray(String[]::new));
      return new RealPath(
          context,
          context.getBean(TenantContext.class),
          context.getBean(EnvelopeRepository.class),
          context.getBean(SigningLinkRepository.class),
          context.getBean(FileRepository.class));
    }

    /**
     * Cria pelos repositórios, numa transação do {@code TenantContext}, um arquivo e um envelope
     * com documento, signatário, campo, link e sessão.
     */
    Ids createEnvelope(UuidV7Generator generator, UUID location, Tenant tenant, Instant now) {
      Ids ids = newIds(generator, location);
      EnvelopeRows.Tenant rows = tenant.rows();
      tenants.run(
          tenant.scope(),
          status -> {
            files.insert(
                new FileRepository.NewFile(
                    ids.file(),
                    tenant.organizationId(),
                    tenant.accountId(),
                    tenant.environment(),
                    location,
                    "documents/" + ids.file() + "/original.pdf",
                    1024,
                    now,
                    now.plus(Duration.ofDays(7))));
            envelopes.insertEnvelope(
                new EnvelopeRows.NewEnvelope(
                    ids.envelope(),
                    rows,
                    "ref-" + ids.envelope(),
                    "parallel",
                    now.plus(Duration.ofDays(30)),
                    true,
                    "before_content",
                    now,
                    null,
                    null));
            envelopes.insertDocument(
                new EnvelopeRows.NewDocument(
                    ids.document(),
                    ids.envelope(),
                    rows,
                    0,
                    "document.pdf",
                    ids.file(),
                    randomBytes(32),
                    "documents/" + ids.file() + "/original.pdf"));
            envelopes.insertSigner(
                new EnvelopeRows.NewSigner(
                    ids.signer(),
                    ids.envelope(),
                    rows,
                    "signer-ref",
                    "party",
                    1,
                    "[]",
                    true,
                    "{}",
                    UUID.randomUUID(),
                    ciphertext(),
                    ciphertext(),
                    null,
                    "s***@***.com",
                    null,
                    now));
            envelopes.insertSignatureField(
                new EnvelopeRows.NewSignatureField(
                    ids.field(), ids.document(), ids.signer(), rows, 1, 10, 20, 100, 40));
            links.insertLink(
                new EnvelopeRows.NewSigningLink(
                    ids.link(), ids.signer(), rows, randomBytes(32), "creation", now));
            links.insertSession(
                new EnvelopeRows.NewSigningSession(
                    ids.session(),
                    ids.link(),
                    rows,
                    randomBytes(32),
                    now.plus(Duration.ofHours(2)),
                    now));
          });
      return ids;
    }

    @Override
    public void close() {
      context.close();
    }
  }

  // Sem @Configuration, para a varredura de componentes dos outros testes não a encontrar.

  /** Aplicação com a configuração automática real e os repositórios do envelope. */
  @EnableAutoConfiguration
  static class EnvelopeApplication {

    @Bean
    UuidV7Generator uuidV7Generator(Clock clock) {
      return new UuidV7Generator(clock);
    }

    @Bean
    EnvelopeRepository envelopeRepository(DataSource dataSource) {
      return new EnvelopeRepository(dataSource);
    }

    @Bean
    SigningLinkRepository signingLinkRepository(DataSource dataSource) {
      return new SigningLinkRepository(dataSource);
    }

    @Bean
    FileRepository fileRepository(DataSource dataSource) {
      return new FileRepository(dataSource);
    }
  }
}
