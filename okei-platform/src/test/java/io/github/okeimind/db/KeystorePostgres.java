package io.github.okeimind.db;

import io.github.okeimind.testing.ContainerStartup;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.flywaydb.core.Flyway;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Keystore de teste: uma instância {@code postgres:18} separada da do banco principal, com as
 * migrações de {@code db/keystore} aplicadas pelo administrador. As senhas, do administrador e dos
 * papéis {@code ks_migrator} e {@code ks_app}, são geradas por código a cada execução.
 *
 * <p>Depois das migrações, o servidor fica com {@code max_wal_size} de {@value #MAX_WAL_SIZE}, o
 * teto da configuração do keystore, por {@code ALTER SYSTEM}: o ciclo de WAL depois de cada rodada
 * da reescrita dá uma volta no anel, e o padrão do PostgreSQL (1 GB) faria cada ciclo de teste
 * escrever 66 segmentos. Pelo {@code ALTER SYSTEM}, e não pela linha de comando, o teste do ciclo
 * consegue trocar o valor.
 */
public final class KeystorePostgres {

  public static final String DATABASE = "okei_keystore";
  public static final String ADMIN = "okei_keystore_admin";
  public static final String MAX_WAL_SIZE = "256MB";

  private static final SecureRandom RANDOM = new SecureRandom();

  private final PostgreSQLContainer container;
  private final Map<String, String> rolePasswords = new ConcurrentHashMap<>();

  private KeystorePostgres(PostgreSQLContainer container) {
    this.container = container;
  }

  public static PostgreSQLContainer newContainer() {
    return ContainerStartup.waitingFor(
        new PostgreSQLContainer(DockerImageName.parse(MigratedPostgres.IMAGE))
            .withDatabaseName(DATABASE)
            .withUsername(ADMIN)
            .withPassword(generatedPassword()),
        MigratedPostgres.ready());
  }

  /** Aplica as migrações de {@code db/keystore} com o administrador e devolve o acesso. */
  public static KeystorePostgres migrate(PostgreSQLContainer container) {
    flyway(container.getJdbcUrl(), container.getUsername(), container.getPassword()).migrate();
    KeystorePostgres keystore = new KeystorePostgres(container);
    keystore.executeAsAdmin("ALTER SYSTEM SET max_wal_size = '" + MAX_WAL_SIZE + "'");
    keystore.executeAsAdmin("SELECT pg_reload_conf()");
    return keystore;
  }

  static Flyway flyway(String url, String user, String password) {
    return Flyway.configure()
        .dataSource(url, user, password)
        .locations("classpath:db/keystore")
        .load();
  }

  public PostgreSQLContainer container() {
    return container;
  }

  public String jdbcUrl() {
    return container.getJdbcUrl();
  }

  /** Conexão do administrador, superusuário do contêiner. */
  public Connection admin() throws SQLException {
    return DriverManager.getConnection(
        container.getJdbcUrl(), container.getUsername(), container.getPassword());
  }

  /** Conexão do papel de runtime {@code ks_app}, em autocommit. */
  public Connection app() throws SQLException {
    return connectAs("ks_app");
  }

  /** Conexão com um papel do keystore. A senha é definida por ALTER ROLE no primeiro uso. */
  public Connection connectAs(String role) throws SQLException {
    return DriverManager.getConnection(container.getJdbcUrl(), role, passwordOf(role));
  }

  public String passwordOf(String role) throws SQLException {
    String existing = rolePasswords.get(role);
    if (existing != null) {
      return existing;
    }
    if (!role.matches("[a-z_]+")) {
      throw new IllegalArgumentException("unexpected role name");
    }
    String password = generatedPassword();
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      statement.execute("ALTER ROLE " + role + " PASSWORD '" + password + "'");
    }
    rolePasswords.put(role, password);
    return password;
  }

  /** Executa um comando com o administrador. */
  public void executeAsAdmin(String sql) {
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      statement.execute(sql);
    } catch (SQLException e) {
      throw new IllegalStateException("keystore admin SQL failed", e);
    }
  }

  static String generatedPassword() {
    byte[] bytes = new byte[24];
    RANDOM.nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }
}
