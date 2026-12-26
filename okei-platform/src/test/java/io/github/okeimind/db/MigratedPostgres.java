package io.github.okeimind.db;

import io.github.okeimind.testing.ContainerStartup;
import io.github.okeimind.testing.LoopbackPostgres;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.flywaydb.core.Flyway;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitStrategy;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * PostgreSQL de teste com as migrações reais aplicadas pelo usuário administrador do contêiner.
 *
 * <p>Usa a mesma imagem do ambiente local. As senhas, do administrador e dos papéis, são geradas
 * por código a cada execução. Os testes de outros pacotes, como o da fila de jobs, usam a mesma
 * classe.
 */
public final class MigratedPostgres {

  static final String IMAGE = "postgres:18";

  private static final SecureRandom RANDOM = new SecureRandom();

  private final PostgreSQLContainer container;
  private final String migrationUser;
  private final String migrationPassword;
  private final Map<String, String> rolePasswords = new ConcurrentHashMap<>();

  private MigratedPostgres(
      PostgreSQLContainer container, String migrationUser, String migrationPassword) {
    this.container = container;
    this.migrationUser = migrationUser;
    this.migrationPassword = migrationPassword;
  }

  public static PostgreSQLContainer newContainer() {
    return ContainerStartup.waitingFor(
        new LoopbackPostgres(DockerImageName.parse(IMAGE))
            .withDatabaseName("okei")
            .withUsername("okei_admin")
            .withPassword(generatedPassword()),
        ready());
  }

  /**
   * Espera do PostgreSQL, a mesma do Testcontainers: a frase de banco pronto duas vezes, porque o
   * script de inicialização da imagem reinicia o servidor.
   */
  static WaitStrategy ready() {
    return Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2);
  }

  /** Aplica as migrações de {@code db/migration} com o administrador e devolve o acesso. */
  public static MigratedPostgres migrate(PostgreSQLContainer container) {
    migrate(container.getJdbcUrl(), container);
    return new MigratedPostgres(container, container.getUsername(), container.getPassword());
  }

  /**
   * Como {@link #migrate(PostgreSQLContainer)}, com um administrador sem superusuário, que recebe a
   * posse do banco do contêiner. {@link #admin()} continua sendo o superusuário, para o apoio dos
   * testes.
   */
  public static MigratedPostgres migrateAsManagedAdministrator(PostgreSQLContainer container)
      throws SQLException {
    ManagedAdministrator administrator =
        ManagedAdministrator.create(container, ManagedAdministrator.MAIN_ATTRIBUTES);
    administrator.takeOver(container.getDatabaseName());
    administrator.flyway(container.getDatabaseName(), "classpath:db/migration").load().migrate();
    return new MigratedPostgres(container, administrator.name(), administrator.password());
  }

  /** Papel que aplicou as migrações. */
  public String migrationUser() {
    return migrationUser;
  }

  /** Cria outro banco do cluster, com quem migra como dono, e devolve a URL dele. */
  String createDatabase(String name) throws SQLException {
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      statement.execute("CREATE DATABASE " + name + " OWNER " + migrationUser);
    }
    return jdbcUrlOf(container, name);
  }

  /** Aplica as migrações noutro banco do cluster com quem migrou o primeiro. */
  void migrateDatabase(String jdbcUrl, String... extraLocations) {
    migrate(jdbcUrl, migrationUser, migrationPassword, Map.of(), extraLocations);
  }

  /**
   * Aplica as migrações num banco do mesmo cluster, indicado pela URL, com o administrador. Os
   * locais extras somam migrações de teste às de {@code db/migration}.
   */
  static void migrate(String jdbcUrl, PostgreSQLContainer container, String... extraLocations) {
    migrate(jdbcUrl, container, Map.of(), extraLocations);
  }

  /** Como {@link #migrate(String, PostgreSQLContainer, String...)}, com placeholders do Flyway. */
  static void migrate(
      String jdbcUrl,
      PostgreSQLContainer container,
      Map<String, String> placeholders,
      String... extraLocations) {
    migrate(
        jdbcUrl, container.getUsername(), container.getPassword(), placeholders, extraLocations);
  }

  private static void migrate(
      String jdbcUrl,
      String user,
      String password,
      Map<String, String> placeholders,
      String... extraLocations) {
    String[] locations = new String[extraLocations.length + 1];
    locations[0] = "classpath:db/migration";
    System.arraycopy(extraLocations, 0, locations, 1, extraLocations.length);
    Flyway.configure()
        .dataSource(jdbcUrl, user, password)
        .locations(locations)
        .placeholders(placeholders)
        .load()
        .migrate();
  }

  /** URL JDBC de outro banco do mesmo cluster do contêiner. */
  static String jdbcUrlOf(PostgreSQLContainer container, String database) {
    return "jdbc:postgresql://"
        + container.getHost()
        + ":"
        + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
        + "/"
        + database;
  }

  public PostgreSQLContainer container() {
    return container;
  }

  /** Conexão com o administrador do banco, que é superusuário e ignora a RLS. */
  public Connection admin() throws SQLException {
    return DriverManager.getConnection(
        container.getJdbcUrl(), container.getUsername(), container.getPassword());
  }

  /** Conexão com quem aplicou as migrações, que herda o {@code app_migrator}, dono das tabelas. */
  Connection migrationAdministrator() throws SQLException {
    return DriverManager.getConnection(container.getJdbcUrl(), migrationUser, migrationPassword);
  }

  /** Conexão com um dos papéis da migração. A senha é definida por ALTER ROLE no primeiro uso. */
  public Connection connectAs(String role) throws SQLException {
    return DriverManager.getConnection(container.getJdbcUrl(), role, passwordOf(role));
  }

  public String passwordOf(String role) throws SQLException {
    String existing = rolePasswords.get(role);
    if (existing != null) {
      return existing;
    }
    String password = generatedPassword();
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "ALTER ROLE " + quoteIdentifier(admin, role) + " PASSWORD '" + password + "'");
    }
    rolePasswords.put(role, password);
    return password;
  }

  private static String quoteIdentifier(Connection connection, String identifier)
      throws SQLException {
    try (var statement = connection.prepareStatement("SELECT quote_ident(?)")) {
      statement.setString(1, identifier);
      try (var result = statement.executeQuery()) {
        result.next();
        return result.getString(1);
      }
    }
  }

  static String generatedPassword() {
    byte[] bytes = new byte[24];
    RANDOM.nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }
}
