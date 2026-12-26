package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.RoleProcesses;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A conferência dos prazos na subida de cada papel, com os dois bancos migrados e os papéis reais:
 * cada processo sobe com os prazos do repositório, e não sobe com um pool sem prazo, com prazo de
 * resposta igual ao do servidor ou com o papel sem prazo no servidor.
 */
@Testcontainers
class DatabaseTimeoutsBootIT {

  private static final String DRIVER = "spring.datasource.hikari.data-source-properties.";

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();
  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  private static MigratedPostgres database;
  private static KeystorePostgres keystore;
  private static RoleProcesses processes;

  @BeforeAll
  static void migrate() {
    database = MigratedPostgres.migrate(MAIN);
    keystore = KeystorePostgres.migrate(KEYSTORE);
    processes = new RoleProcesses(database, keystore);
  }

  /** O prazo que o servidor dá a cada conexão, com as opções do limitador por cima do papel. */
  @ParameterizedTest
  @CsvSource({
    "api, keystore=3s main=10s rate limiter=150ms",
    "worker, keystore=3s keystore maintenance=30s main=30s",
    "seal, keystore=3s main=10s",
    "validator, main=2s",
    "ops, main=1min"
  })
  void everyProcessStartsWithTheTimeoutsOfTheRepository(String process, String expected)
      throws SQLException {
    try (ConfigurableApplicationContext context = processes.start(process)) {
      Map<String, String> server = new TreeMap<>();
      for (Map.Entry<String, HikariDataSource> pool : RolePools.of(context).entrySet()) {
        server.put(pool.getKey(), statementTimeout(pool.getValue()));
      }
      StringBuilder found = new StringBuilder();
      server.forEach((name, value) -> found.append(name).append('=').append(value).append(' '));
      assertThat(found.toString().strip()).isEqualTo(expected);
    }
  }

  /** No limite, por processo: igual ao do servidor, recusado; um segundo a mais, sobe. */
  @ParameterizedTest
  @CsvSource({
    "api, " + DRIVER + "socketTimeout, 10, 11, main",
    "worker, " + DRIVER + "socketTimeout, 30, 31, main",
    "seal, " + DRIVER + "socketTimeout, 10, 11, main",
    "validator, " + DRIVER + "socketTimeout, 2, 3, main",
    "ops, " + DRIVER + "socketTimeout, 60, 61, main",
    "seal, okei.keystore.datasource.socket-timeout, 3s, 4s, keystore",
    "worker, okei.keystore.maintenance.socket-timeout, 30s, 31s, keystore maintenance"
  })
  void socketTimeoutMustPassTheOneOfTheServer(
      String process, String property, String equal, String above, String pool)
      throws SQLException {
    assertThat(refusal(process, property + "=" + equal))
        .contains(property, "the " + pool + " pool")
        .doesNotContain(equal + " ", "=" + equal);

    processes.start(process, property + "=" + above).close();
  }

  @ParameterizedTest
  @CsvSource({
    "api, " + DRIVER + "connectTimeout",
    "api, okei.api.rate-limit.socket-timeout",
    "api, okei.api.rate-limit.login-timeout",
    "worker, " + DRIVER + "loginTimeout",
    "worker, okei.keystore.maintenance.connect-timeout",
    "seal, okei.keystore.datasource.login-timeout",
    "validator, " + DRIVER + "socketTimeout",
    "ops, " + DRIVER + "socketTimeout"
  })
  void poolWithoutALimitIsRefused(String process, String property) {
    assertThat(refusal(process, property + "=0")).contains(property, "above zero");
  }

  @Test
  void roleWithoutATimeoutInTheServerIsRefused() throws SQLException {
    admin("ALTER ROLE app_validator SET statement_timeout = 0");
    try {
      assertThat(refusal("validator"))
          .contains("the main pool has no statement_timeout in the ", "Apply the migrations");
    } finally {
      admin("ALTER ROLE app_validator SET statement_timeout = '2s'");
    }
    processes.start("validator").close();
  }

  private static String refusal(String process, String... extra) {
    Throwable failure = catchThrowable(() -> processes.start(process, extra).close());
    assertThat(failure).as("o processo não pode subir").isNotNull();
    Throwable root = failure;
    while (root.getCause() != null) {
      root = root.getCause();
    }
    assertThat(root).isInstanceOf(DatabaseTimeoutsRefusedException.class);
    assertThat(root.getMessage()).startsWith("Refusing to start: ").doesNotContain("jdbc:");
    return root.getMessage();
  }

  private static String statementTimeout(HikariDataSource pool) throws SQLException {
    try (Connection connection = pool.getConnection();
        Statement statement = connection.createStatement();
        ResultSet row = statement.executeQuery("SHOW statement_timeout")) {
      row.next();
      return row.getString(1);
    }
  }

  private static void admin(String sql) throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(sql);
    }
  }
}
