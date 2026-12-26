package io.github.okeimind.api.internal.ratelimit;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.shared.PoolTimeouts;
import java.time.Duration;

/**
 * Pool próprio do limitador: um {@code HikariDataSource} à parte do pool do negócio, com o mesmo
 * papel do banco, que nenhum outro código usa. Cada conexão nasce com o {@code lock_timeout} e o
 * {@code statement_timeout} da sessão pelo parâmetro {@code options} do driver, e com o nome de
 * aplicação {@value #APPLICATION_NAME}, que a distingue no {@code pg_stat_activity}. A subida não
 * espera por conexão: o pool abre em segundo plano as que mantém paradas. As outras abrem com o
 * uso, até o tamanho do pool, e fecham depois de ociosas. O limite de conexões é do servidor, e
 * cada instância conta nele.
 */
public final class LimiterDataSource {

  /** Nome de aplicação das conexões do limitador e do pool. */
  public static final String APPLICATION_NAME = "okei-ratelimit";

  /** Menor espera por conexão que o HikariCP aceita ({@code com.zaxxer.hikari.timeoutMs.floor}). */
  static final Duration CONNECTION_TIMEOUT = Duration.ofMillis(250);

  /** Constante: o piso do HikariCP é o mesmo, e a subida recusa validação maior que a espera. */
  static final Duration VALIDATION_TIMEOUT = Duration.ofMillis(250);

  private LimiterDataSource() {}

  /**
   * O pool com até {@code size} conexões, das quais mantém {@code minimumIdle} sem uso (ou todas,
   * no pool menor que isso), os dois tempos máximos na sessão e os prazos do cliente.
   */
  public static HikariDataSource create(
      String url,
      String username,
      String password,
      int size,
      int minimumIdle,
      Duration lockTimeout,
      Duration statementTimeout,
      PoolTimeouts timeouts) {
    if (size < 1) {
      throw new IllegalArgumentException("okei.api.rate-limit.pool-size must be at least 1");
    }
    if (minimumIdle < 1) {
      throw new IllegalArgumentException(
          "okei.api.rate-limit.pool-minimum-idle must be at least 1");
    }
    HikariConfig config = new HikariConfig();
    config.setPoolName(APPLICATION_NAME);
    config.setJdbcUrl(url);
    config.setUsername(username);
    config.setPassword(password);
    config.setMaximumPoolSize(size);
    config.setMinimumIdle(Math.min(minimumIdle, size));
    config.setConnectionTimeout(CONNECTION_TIMEOUT.toMillis());
    config.setValidationTimeout(VALIDATION_TIMEOUT.toMillis());
    config.setInitializationFailTimeout(-1);
    config.addDataSourceProperty("ApplicationName", APPLICATION_NAME);
    config.addDataSourceProperty(
        "options",
        "-c lock_timeout="
            + millis(lockTimeout)
            + "ms -c statement_timeout="
            + millis(statementTimeout)
            + "ms");
    timeouts.applyTo(config);
    return new HikariDataSource(config);
  }

  private static long millis(Duration value) {
    if (value.isNegative() || value.isZero()) {
      throw new IllegalArgumentException("rate limit database timeouts must be positive");
    }
    return Math.max(1, value.toMillis());
  }
}
