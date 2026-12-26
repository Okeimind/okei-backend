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
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.jspecify.annotations.Nullable;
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

  private final String migrationUser;
  private final String migrationPassword;

  /** O administrador sem superusuário que migrou, ou nulo se foi o superusuário do contêiner. */
  private final @Nullable ManagedAdministrator administrator;

  private KeystorePostgres(
      PostgreSQLContainer container, @Nullable ManagedAdministrator administrator) {
    this.container = container;
    this.administrator = administrator;
    this.migrationUser = administrator == null ? container.getUsername() : administrator.name();
    this.migrationPassword =
        administrator == null ? container.getPassword() : administrator.password();
  }

  public static PostgreSQLContainer newContainer() {
    return ContainerStartup.waitingFor(
        new LoopbackPostgres(DockerImageName.parse(MigratedPostgres.IMAGE))
            .withDatabaseName(DATABASE)
            .withUsername(ADMIN)
            .withPassword(generatedPassword()),
        MigratedPostgres.ready());
  }

  /** Aplica as migrações de {@code db/keystore} com o administrador e devolve o acesso. */
  public static KeystorePostgres migrate(PostgreSQLContainer container) {
    flyway(container.getJdbcUrl(), container.getUsername(), container.getPassword()).migrate();
    return configured(new KeystorePostgres(container, null));
  }

  /**
   * Como {@link #migrate(PostgreSQLContainer)}, com um administrador sem superusuário, dono do
   * banco e com os direitos de WAL que ele repassa. {@link #admin()} continua sendo o superusuário.
   */
  static KeystorePostgres migrateAsManagedAdministrator(PostgreSQLContainer container)
      throws SQLException {
    ManagedAdministrator administrator =
        ManagedAdministrator.create(container, ManagedAdministrator.KEYSTORE_ATTRIBUTES);
    administrator.takeOver(DATABASE);
    administrator.receiveWalRights(DATABASE);
    administrator.flyway(DATABASE, "classpath:db/keystore").load().migrate();
    return configured(new KeystorePostgres(container, administrator));
  }

  /** Papel que aplicou as migrações. */
  String migrationUser() {
    return migrationUser;
  }

  /** Cria outro banco do cluster, pronto para quem migra, e devolve a URL dele. */
  String createDatabase(String name) throws SQLException {
    executeAsAdmin("CREATE DATABASE " + name + " OWNER " + migrationUser);
    if (administrator != null) {
      administrator.receiveWalRights(name);
    }
    return MigratedPostgres.jdbcUrlOf(container, name);
  }

  /** Flyway do keystore num banco do cluster, com quem migrou o primeiro. */
  FluentConfiguration flyway(String url) {
    return Flyway.configure()
        .dataSource(url, migrationUser, migrationPassword)
        .locations("classpath:db/keystore");
  }

  private static KeystorePostgres configured(KeystorePostgres keystore) {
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

  /**
   * Põe os instantes do ciclo de WAL, com o batimento em 0, e confirma. O gatilho recusa instante
   * de fora também do dono, e por isso ele é desligado nesta transação: só o banco de teste faz
   * isso. Os dois valores são expressões SQL, em geral sobre {@code statement_timestamp()}.
   */
  public void setWalCycle(String pendingSince, String succeededAt) {
    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      admin.setAutoCommit(false);
      statement.execute("SET LOCAL ROLE ks_migrator");
      statement.execute(
          "ALTER TABLE public.maintenance_run DISABLE TRIGGER maintenance_run_database_time");
      statement.execute(
          "UPDATE public.maintenance_run SET beat = 0, pending_since = "
              + pendingSince
              + ", succeeded_at = "
              + succeededAt
              + " WHERE task = 'wal_cycle'");
      statement.execute(
          "ALTER TABLE public.maintenance_run ENABLE TRIGGER maintenance_run_database_time");
      admin.commit();
    } catch (SQLException e) {
      throw new IllegalStateException("keystore WAL cycle fixture failed", e);
    }
  }

  static String generatedPassword() {
    byte[] bytes = new byte[24];
    RANDOM.nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }
}
