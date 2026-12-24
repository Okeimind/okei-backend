package io.github.okeimind.api.internal.ratelimit;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;

/**
 * Pool próprio do limitador: um {@code HikariDataSource} à parte do pool do negócio, com o mesmo
 * papel do banco, que nenhum outro código usa. Cada conexão nasce com o {@code lock_timeout} e o
 * {@code statement_timeout} da sessão pelo parâmetro {@code options} do driver, e com o nome de
 * aplicação {@value #APPLICATION_NAME}, que a distingue no {@code pg_stat_activity}. O pool não
 * abre conexão na subida, para o limitador não pesar nela; a primeira consulta abre. Parado, ele
 * mantém {@value #MINIMUM_IDLE} conexão; as outras abrem com o uso, até o tamanho do pool, e fecham
 * depois de ociosas. O limite de conexões é do servidor, e cada instância conta nele.
 */
public final class LimiterDataSource {

  /** Nome de aplicação das conexões do limitador e do pool. */
  public static final String APPLICATION_NAME = "okei-ratelimit";

  /** Menor espera por conexão que o HikariCP aceita ({@code com.zaxxer.hikari.timeoutMs.floor}). */
  static final Duration CONNECTION_TIMEOUT = Duration.ofMillis(250);

  /** Conexões que o pool mantém sem uso, qualquer que seja o tamanho dele. */
  static final int MINIMUM_IDLE = 1;

  private LimiterDataSource() {}

  /** O pool com até {@code size} conexões e os dois tempos máximos na sessão. */
  public static HikariDataSource create(
      String url,
      String username,
      String password,
      int size,
      Duration lockTimeout,
      Duration statementTimeout) {
    if (size < 1) {
      throw new IllegalArgumentException("okei.api.rate-limit.pool-size must be at least 1");
    }
    HikariConfig config = new HikariConfig();
    config.setPoolName(APPLICATION_NAME);
    config.setJdbcUrl(url);
    config.setUsername(username);
    config.setPassword(password);
    config.setMaximumPoolSize(size);
    config.setMinimumIdle(MINIMUM_IDLE);
    config.setConnectionTimeout(CONNECTION_TIMEOUT.toMillis());
    config.setInitializationFailTimeout(-1);
    config.addDataSourceProperty("ApplicationName", APPLICATION_NAME);
    config.addDataSourceProperty(
        "options",
        "-c lock_timeout="
            + millis(lockTimeout)
            + "ms -c statement_timeout="
            + millis(statementTimeout)
            + "ms");
    return new HikariDataSource(config);
  }

  private static long millis(Duration value) {
    if (value.isNegative() || value.isZero()) {
      throw new IllegalArgumentException("rate limit database timeouts must be positive");
    }
    return Math.max(1, value.toMillis());
  }
}
