package io.github.okeimind.db;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Administrador do banco sem superusuário, como num PostgreSQL gerenciado, criado pelo superusuário
 * do contêiner com senha gerada por código. O superusuário só prepara o cenário: quem migra é ele.
 */
final class ManagedAdministrator {

  /** Atributos do administrador do banco principal, só os que o guia pede. */
  static final String MAIN_ATTRIBUTES = "NOSUPERUSER CREATEROLE BYPASSRLS";

  /** Atributos do administrador do keystore. */
  static final String KEYSTORE_ATTRIBUTES = "NOSUPERUSER CREATEROLE";

  private static final String NAME = "okei_managed_admin";

  private static final Pattern GRANT_OF_THE_HINT = Pattern.compile("runs: (GRANT [^;]+);");

  private final PostgreSQLContainer container;
  private final String password;

  private ManagedAdministrator(PostgreSQLContainer container, String password) {
    this.container = container;
    this.password = password;
  }

  static ManagedAdministrator create(PostgreSQLContainer container, String attributes)
      throws SQLException {
    ManagedAdministrator administrator =
        new ManagedAdministrator(container, MigratedPostgres.generatedPassword());
    administrator.superuser(
        "postgres",
        "CREATE ROLE "
            + NAME
            + " LOGIN "
            + attributes
            + " PASSWORD '"
            + administrator.password
            + "'");
    return administrator;
  }

  String name() {
    return NAME;
  }

  String password() {
    return password;
  }

  /** Passa a este administrador a posse de um banco que já existe. */
  void takeOver(String database) throws SQLException {
    superuser("postgres", "ALTER DATABASE " + database + " OWNER TO " + NAME);
  }

  /** Banco novo, com este administrador como dono. */
  void createDatabase(String database) throws SQLException {
    superuser("postgres", "CREATE DATABASE " + database + " OWNER " + NAME);
  }

  /**
   * Os direitos que a migração do ciclo de WAL repassa ao {@code ks_maintainer}. O das funções vale
   * por banco; o papel {@code pg_checkpoint}, no cluster, e só para repassar.
   */
  void receiveWalRights(String database) throws SQLException {
    superuser(
        database,
        "GRANT EXECUTE ON FUNCTION pg_catalog.pg_switch_wal() TO " + NAME + " WITH GRANT OPTION",
        "GRANT EXECUTE ON FUNCTION pg_catalog.pg_ls_waldir() TO " + NAME + " WITH GRANT OPTION",
        "GRANT pg_checkpoint TO " + NAME + " WITH ADMIN TRUE, INHERIT FALSE, SET FALSE");
  }

  FluentConfiguration flyway(String database, String location) {
    return Flyway.configure().dataSource(url(database), NAME, password).locations(location);
  }

  /** Aplica a cadeia e devolve os avisos que o Flyway escreveu no log. */
  List<String> migrationWarnings(String database, String location) {
    return warningsOf(() -> flyway(database, location).load().migrate());
  }

  /** Os avisos que o Flyway escreve no log enquanto a migração roda. */
  static List<String> warningsOf(Runnable migration) {
    Logger logger = (Logger) LoggerFactory.getLogger("org.flywaydb");
    ListAppender<ILoggingEvent> log = new ListAppender<>();
    log.start();
    logger.addAppender(log);
    try {
      migration.run();
    } finally {
      logger.detachAppender(log);
    }
    return log.list.stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  /** Comandos deste administrador. */
  void run(String database, String... statements) throws SQLException {
    try (Connection connection = connect(database)) {
      execute(connection, statements);
    }
  }

  Connection connect(String database) throws SQLException {
    return DriverManager.getConnection(url(database), NAME, password);
  }

  // Superusuário do contêiner

  void superuser(String database, String... statements) throws SQLException {
    try (Connection connection = superuserConnection(database)) {
      execute(connection, statements);
    }
  }

  List<String> query(String database, String sql) throws SQLException {
    List<String> values = new ArrayList<>();
    try (Connection connection = superuserConnection(database);
        Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }

  /** Atributos de um papel, na ordem fixa do texto. */
  String attributes(String role) throws SQLException {
    return String.join(
        "",
        query(
            "postgres",
            "SELECT 'login=' || rolcanlogin || ' super=' || rolsuper || ' createdb=' || rolcreatedb"
                + " || ' createrole=' || rolcreaterole || ' replication=' || rolreplication"
                + " || ' bypassrls=' || rolbypassrls FROM pg_roles WHERE rolname = '"
                + role
                + "'"));
  }

  /** Apaga os bancos e os papéis com o prefixo dado: os papéis são do cluster, não do banco. */
  void cleanUp(List<String> databases, String rolePrefix) throws SQLException {
    for (String database : databases) {
      superuser("postgres", "DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
    }
    for (String role :
        query(
            "postgres",
            "SELECT rolname FROM pg_roles WHERE starts_with(rolname, '" + rolePrefix + "')")) {
      superuser("postgres", "DROP ROLE " + role);
    }
  }

  /** Volta quando a migração do banco espera por uma trava, ou quando ela acaba. */
  void awaitLockWait(String database, Future<?> migration)
      throws SQLException, InterruptedException {
    String waiting =
        "SELECT pid::text FROM pg_stat_activity WHERE datname = '"
            + database
            + "' AND wait_event_type = 'Lock'";
    for (int attempt = 0; attempt < 1200; attempt++) {
      if (migration.isDone() || !query("postgres", waiting).isEmpty()) {
        return;
      }
      Thread.sleep(50);
    }
    throw new IllegalStateException("the migration of " + database + " never waited for a lock");
  }

  private Connection superuserConnection(String database) throws SQLException {
    return DriverManager.getConnection(
        url(database), container.getUsername(), container.getPassword());
  }

  private String url(String database) {
    return MigratedPostgres.jdbcUrlOf(container, database);
  }

  private static void execute(Connection connection, String... statements) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      for (String sql : statements) {
        statement.execute(sql);
      }
    }
  }

  /** Nome do atributo em {@link #attributes(String)}. */
  static String attributeName(String clause) {
    return clause.equals("SUPERUSER") ? "super" : clause.toLowerCase(Locale.ROOT);
  }

  /** Mensagens da falha e das causas dela, como o operador as lê. */
  static String messages(Throwable failure) {
    StringBuilder text = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      text.append(cause.getMessage()).append('\n');
    }
    return text.toString();
  }

  /** O {@code GRANT} que o {@code HINT} da recusa manda rodar, para o teste rodar esse mesmo. */
  static String grantOfTheHint(Throwable failure) {
    Matcher command = GRANT_OF_THE_HINT.matcher(messages(failure));
    if (!command.find()) {
      throw new AssertionError("a recusa não traz o comando: " + messages(failure));
    }
    return command.group(1);
  }
}
