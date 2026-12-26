package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.util.DriverDataSource;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Dois pools no mesmo processo, contra um servidor que aceita o TCP e não responde: cada um desiste
 * do login no próprio prazo. O HikariCP grava um prazo de login global no {@link DriverManager}, em
 * que o último pool criado vale para todos.
 */
class PoolLoginTimeoutTest {

  private static final Duration SHORT = Duration.ofSeconds(1);
  private static final Duration LONG = Duration.ofSeconds(4);

  private final int globalBefore = DriverManager.getLoginTimeout();

  @AfterEach
  void restoreTheGlobalTimeout() {
    DriverManager.setLoginTimeout(globalBefore);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void eachPoolGivesUpTheLoginInItsOwnTime(boolean shortFirst) throws Exception {
    try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        HikariDataSource first = pool(silent, shortFirst ? SHORT : LONG, 10_000);
        HikariDataSource second = pool(silent, shortFirst ? LONG : SHORT, 250)) {
      assertThat(DriverManager.getLoginTimeout()).as("deixado pelo último pool").isEqualTo(1);

      Duration shorter = login(shortFirst ? first : second);
      Duration longer = login(shortFirst ? second : first);

      assertThat(shorter).isBetween(Duration.ofMillis(900), Duration.ofMillis(3900));
      assertThat(longer).isBetween(Duration.ofMillis(3900), Duration.ofSeconds(15));
    }
  }

  private static HikariDataSource pool(ServerSocket server, Duration login, long connectionWait) {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(
        "jdbc:postgresql://127.0.0.1:" + server.getLocalPort() + "/none?sslmode=disable");
    config.setUsername("nobody");
    config.setPassword("none");
    config.setMinimumIdle(0);
    config.setConnectionTimeout(connectionWait);
    config.setInitializationFailTimeout(-1);
    new PoolTimeouts(Duration.ofSeconds(2), Duration.ofSeconds(20), login).applyTo(config);
    return new HikariDataSource(config);
  }

  /** Uma abertura de conexão pela fonte que o pool usa, medida sem a espera por conexão livre. */
  private static Duration login(HikariDataSource pool) throws SQLException {
    DriverDataSource source = pool.unwrap(DriverDataSource.class);
    long start = System.nanoTime();
    assertThatExceptionOfType(SQLException.class).isThrownBy(source::getConnection);
    return Duration.ofNanos(System.nanoTime() - start);
  }
}
