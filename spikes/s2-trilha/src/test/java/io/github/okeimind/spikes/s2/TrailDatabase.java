package io.github.okeimind.spikes.s2;

import io.github.okeimind.spikes.s2.trail.AuditTrail;
import io.github.okeimind.spikes.s2.trail.TenantRef;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * PostgreSQL 18 de teste, um contêiner por execução da JVM, com a V1 do okei-platform e o esquema
 * do spike. {@link #newDatabase()} cria outro banco no mesmo cluster, para os testes que mexem nos
 * checkpoints, que não têm tenant e seriam vistos por todos os testes do mesmo banco.
 *
 * <p>A V1 é lida da árvore do repositório pelo caminho da propriedade {@code okei.v1.migration}
 * (definida no pom), sem cópia, e aplicada pelo superusuário da imagem, que tem {@code CREATEROLE}
 * e {@code BYPASSRLS}. As senhas, do administrador e dos papéis, são geradas a cada execução.
 */
public final class TrailDatabase {

  static final String IMAGE = "postgres:18";
  private static final String V1_PROPERTY = "okei.v1.migration";
  private static final String V1_FALLBACK =
      "../../okei-platform/src/main/resources/db/migration/V1__baseline_roles.sql";
  private static final SecureRandom RANDOM = new SecureRandom();

  private static final AtomicInteger DATABASES = new AtomicInteger();
  private static TrailDatabase shared;

  private final PostgreSQLContainer container;
  private final String jdbcUrl;
  // Papéis são do cluster: as senhas valem para todos os bancos do contêiner e para os
  // servidores restaurados a partir dele
  private final Map<String, String> rolePasswords;

  private TrailDatabase(
      PostgreSQLContainer container, String jdbcUrl, Map<String, String> rolePasswords) {
    this.container = container;
    this.jdbcUrl = jdbcUrl;
    this.rolePasswords = rolePasswords;
  }

  /** Sobe o contêiner na primeira chamada e aplica a V1 e o esquema da trilha. */
  public static synchronized TrailDatabase shared() {
    if (shared == null) {
      PostgreSQLContainer container =
          new PostgreSQLContainer(DockerImageName.parse(IMAGE))
              .withDatabaseName("okei")
              .withUsername("okei_admin")
              .withPassword(generatedPassword())
              .withCommand("postgres", "-c", "max_connections=200");
      container.start();
      TrailDatabase database =
          new TrailDatabase(container, container.getJdbcUrl(), new ConcurrentHashMap<>());
      database.applySchema();
      shared = database;
    }
    return shared;
  }

  /**
   * Contêiner novo, só deste chamador, com arquivamento de WAL para os testes de restauração. As
   * senhas dos papéis de runtime são definidas já, para entrarem no backup-base. Pare o contêiner
   * no fim.
   */
  public static TrailDatabase startArchiving() throws SQLException {
    PostgreSQLContainer container =
        Pitr.archiving(
            new PostgreSQLContainer(DockerImageName.parse(IMAGE))
                .withDatabaseName("okei")
                .withUsername("okei_admin")
                .withPassword(generatedPassword()));
    container.start();
    TrailDatabase database =
        new TrailDatabase(container, container.getJdbcUrl(), new ConcurrentHashMap<>());
    database.applySchema();
    for (String role : new String[] {"app_api", "app_worker"}) {
      database.connectAs(role).close();
    }
    return database;
  }

  /** O mesmo cluster visto noutra URL (um servidor restaurado), com as mesmas credenciais. */
  public TrailDatabase at(String url) {
    return new TrailDatabase(container, url, rolePasswords);
  }

  public String jdbcUrl() {
    return jdbcUrl;
  }

  /** Banco novo no mesmo cluster, com a V1 e o esquema do spike. */
  public TrailDatabase newDatabase() {
    String name = "okei_s2_" + DATABASES.incrementAndGet();
    executeAsAdmin("CREATE DATABASE " + name);
    String url =
        "jdbc:postgresql://"
            + container.getHost()
            + ":"
            + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
            + "/"
            + name;
    TrailDatabase database = new TrailDatabase(container, url, rolePasswords);
    database.applySchema();
    return database;
  }

  private void applySchema() {
    executeAsAdmin(v1Migration());
    executeAsAdmin(resource("/s2/trail-schema.sql"));
    executeAsAdmin(resource("/s2/anchor-schema.sql"));
    executeAsAdmin(resource("/s2/signer-schema.sql"));
  }

  public PostgreSQLContainer container() {
    return container;
  }

  /** Conexão com o administrador do banco, que é superusuário e ignora a RLS. */
  public Connection admin() throws SQLException {
    return DriverManager.getConnection(jdbcUrl, container.getUsername(), container.getPassword());
  }

  /** Conexão nova com um dos papéis da V1. A senha é definida no primeiro uso. */
  public Connection connectAs(String role) throws SQLException {
    return DriverManager.getConnection(jdbcUrl, role, passwordOf(role));
  }

  /** Conexão do papel {@code app_api} numa transação aberta, com o contexto do tenant. */
  public Connection apiTransaction(TenantRef tenant) throws SQLException {
    Connection connection = connectAs("app_api");
    connection.setAutoCommit(false);
    AuditTrail.openTenantContext(connection, tenant);
    return connection;
  }

  public void executeAsAdmin(String sql) {
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      statement.execute(sql);
    } catch (SQLException e) {
      throw new IllegalStateException("admin SQL failed", e);
    }
  }

  private String passwordOf(String role) throws SQLException {
    if (!role.matches("app_[a-z]+")) {
      throw new IllegalArgumentException("unexpected role name");
    }
    synchronized (rolePasswords) {
      String existing = rolePasswords.get(role);
      if (existing != null) {
        return existing;
      }
      String password = generatedPassword();
      try (Connection admin = admin();
          Statement statement = admin.createStatement()) {
        statement.execute("ALTER ROLE " + role + " PASSWORD '" + password + "'");
      }
      rolePasswords.put(role, password);
      return password;
    }
  }

  private static String v1Migration() {
    Path path = Path.of(System.getProperty(V1_PROPERTY, V1_FALLBACK));
    try {
      return Files.readString(path, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException("V1 migration not found at " + path, e);
    }
  }

  public static String resource(String name) {
    try (InputStream in = TrailDatabase.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("resource not found: " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String generatedPassword() {
    byte[] bytes = new byte[24];
    RANDOM.nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }
}
