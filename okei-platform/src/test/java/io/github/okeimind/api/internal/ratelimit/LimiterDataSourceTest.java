package io.github.okeimind.api.internal.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.shared.PoolTimeouts;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Conexões do pool do limitador, com um driver de mentira no lugar do banco. O limite de conexões
 * do PostgreSQL é um só para todas as instâncias e todos os papéis, e por isso o pool parado não
 * segura todas as dele.
 */
class LimiterDataSourceTest {

  private static final String URL = "jdbc:limiter-test:none";

  /** Tempo de sobra para o que acontece em milissegundos, mesmo com a máquina cheia. */
  private static final Duration AMPLE = Duration.ofSeconds(10);

  private static final Driver DRIVER = new FakeDriver();

  @BeforeAll
  static void registerDriver() throws SQLException {
    DriverManager.registerDriver(DRIVER);
  }

  @AfterAll
  static void deregisterDriver() throws SQLException {
    DriverManager.deregisterDriver(DRIVER);
  }

  /** As paradas abrem sozinhas, sem nenhuma consulta. */
  @ParameterizedTest
  @CsvSource({"4, 1, 1", "4, 2, 2", "16, 2, 2", "1, 2, 1"})
  void idlePoolOpensOnlyItsMinimum(int size, int minimumIdle, int expected) throws Exception {
    try (HikariDataSource pool = pool(size, minimumIdle)) {
      assertThat(pool.getMinimumIdle()).isEqualTo(expected);
      assertThat(pool.getMaximumPoolSize()).isEqualTo(size);
      long until = System.nanoTime() + AMPLE.toNanos();
      while (pool.getHikariPoolMXBean().getIdleConnections() < expected
          && System.nanoTime() < until) {
        Thread.sleep(10);
      }
      assertThat(pool.getHikariPoolMXBean().getTotalConnections()).isEqualTo(expected);
    }
  }

  @Test
  void poolWithoutIdleConnectionsIsRefused() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> pool(4, 0))
        .withMessage("okei.api.rate-limit.pool-minimum-idle must be at least 1");
  }

  /**
   * Com a única conexão emprestada, quem pede outra desiste em 250 ms. O teste mede contra {@link
   * #AMPLE}, 40 vezes maior, para não depender da carga, e longe dos 30 s que são o padrão do
   * HikariCP.
   */
  @Test
  void busyPoolGivesUpWaitingForAConnection() throws Exception {
    try (HikariDataSource pool = pool(1, 1);
        Connection busy = borrow(pool)) {
      assertThat(busy).isNotNull();
      assertTimeoutPreemptively(
          AMPLE,
          () ->
              assertThatExceptionOfType(SQLTransientConnectionException.class)
                  .isThrownBy(pool::getConnection));
      assertThat(pool.getConnectionTimeout()).isEqualTo(250);
    }
  }

  /** Os dois andam juntos: quem mudar a espera tem de rever a validação, que não passa dela. */
  @Test
  void waitAndValidationAreBothTheFloorOfTheLibrary() {
    try (HikariDataSource pool = pool(1, 1)) {
      assertThat(List.of(pool.getConnectionTimeout(), pool.getValidationTimeout()))
          .containsExactly(250L, 250L);
    }
  }

  /** A primeira conexão, que pode passar dos 250 ms enquanto o pool a abre. */
  private static Connection borrow(HikariDataSource pool) throws SQLException {
    long until = System.nanoTime() + AMPLE.toNanos();
    while (true) {
      try {
        return pool.getConnection();
      } catch (SQLTransientConnectionException notYet) {
        if (System.nanoTime() > until) {
          throw notYet;
        }
      }
    }
  }

  private static HikariDataSource pool(int size, int minimumIdle) {
    return LimiterDataSource.create(
        URL,
        "nobody",
        "",
        size,
        minimumIdle,
        Duration.ofMillis(100),
        Duration.ofMillis(150),
        new PoolTimeouts(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1)));
  }

  /** Entrega conexões que não falam com banco nenhum. */
  private static final class FakeDriver implements Driver {

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
      if (!acceptsURL(url)) {
        return null;
      }
      Connection connection = mock(Connection.class);
      when(connection.isValid(anyInt())).thenReturn(true);
      return connection;
    }

    @Override
    public boolean acceptsURL(String url) {
      return URL.equals(url);
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
      return new DriverPropertyInfo[0];
    }

    @Override
    public int getMajorVersion() {
      return 1;
    }

    @Override
    public int getMinorVersion() {
      return 0;
    }

    @Override
    public boolean jdbcCompliant() {
      return false;
    }

    @Override
    public Logger getParentLogger() {
      return Logger.getGlobal();
    }
  }
}
