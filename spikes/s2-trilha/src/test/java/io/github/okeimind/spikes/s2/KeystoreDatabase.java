package io.github.okeimind.spikes.s2;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Keystore de teste: uma segunda instância {@code postgres:18}, separada da do banco principal, com
 * administrador e papéis próprios ({@code ks_migrator} e {@code ks_app}) e o esquema de {@code
 * s2/keystore/keystore-schema.sql}. As senhas são geradas a cada execução.
 */
public final class KeystoreDatabase implements AutoCloseable {

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final AtomicInteger DATABASES = new AtomicInteger();
  private static KeystoreDatabase shared;

  private final PostgreSQLContainer container;
  private final String jdbcUrl;
  private final String appPassword;
  private final boolean owner;

  private KeystoreDatabase(
      PostgreSQLContainer container, String jdbcUrl, String appPassword, boolean owner) {
    this.container = container;
    this.jdbcUrl = jdbcUrl;
    this.appPassword = appPassword;
    this.owner = owner;
  }

  /** Instância única por execução da JVM, sem arquivamento de WAL. */
  public static synchronized KeystoreDatabase shared() {
    if (shared == null) {
      shared = start(newContainer(), false);
    }
    return shared;
  }

  /** Instância nova com arquivamento de WAL, para os testes de restauração. Feche no fim. */
  public static KeystoreDatabase startArchiving() {
    return start(Pitr.archiving(newContainer()), true);
  }

  private static PostgreSQLContainer newContainer() {
    return new PostgreSQLContainer(DockerImageName.parse(TrailDatabase.IMAGE))
        .withDatabaseName("okei_keystore")
        .withUsername("okei_keystore_admin")
        .withPassword(generatedPassword());
  }

  private static KeystoreDatabase start(PostgreSQLContainer container, boolean owner) {
    container.start();
    String appPassword = generatedPassword();
    KeystoreDatabase database =
        new KeystoreDatabase(container, container.getJdbcUrl(), appPassword, owner);
    database.executeAsAdmin(TrailDatabase.resource("/s2/keystore/keystore-schema.sql"));
    database.executeAsAdmin("ALTER ROLE ks_app PASSWORD '" + appPassword + "'");
    return database;
  }

  /**
   * Banco novo no mesmo cluster, com o esquema do keystore, para um teste que quer começar vazio.
   */
  public KeystoreDatabase newDatabase() {
    String name = "okei_keystore_" + DATABASES.incrementAndGet();
    executeAsAdmin("CREATE DATABASE " + name);
    String url =
        "jdbc:postgresql://"
            + container.getHost()
            + ":"
            + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
            + "/"
            + name;
    KeystoreDatabase database = new KeystoreDatabase(container, url, appPassword, false);
    database.executeAsAdmin(TrailDatabase.resource("/s2/keystore/keystore-schema.sql"));
    return database;
  }

  /** O mesmo cluster visto noutra URL (um servidor restaurado), com as mesmas credenciais. */
  public KeystoreDatabase at(String url) {
    return new KeystoreDatabase(container, url, appPassword, false);
  }

  public PostgreSQLContainer container() {
    return container;
  }

  public String jdbcUrl() {
    return jdbcUrl;
  }

  public Connection admin() throws SQLException {
    return DriverManager.getConnection(jdbcUrl, container.getUsername(), container.getPassword());
  }

  /** Conexão do papel de runtime {@code ks_app}, em autocommit. */
  public Connection app() throws SQLException {
    return DriverManager.getConnection(jdbcUrl, "ks_app", appPassword);
  }

  /** Credenciais do papel de runtime, para os testes de separação entre as instâncias. */
  public String appPassword() {
    return appPassword;
  }

  public void executeAsAdmin(String sql) {
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      statement.execute(sql);
    } catch (SQLException e) {
      throw new IllegalStateException("keystore admin SQL failed", e);
    }
  }

  @Override
  public void close() {
    if (owner) {
      container.stop();
    }
  }

  private static String generatedPassword() {
    byte[] bytes = new byte[24];
    RANDOM.nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }
}
