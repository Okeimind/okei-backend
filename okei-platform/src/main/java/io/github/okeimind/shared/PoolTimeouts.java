package io.github.okeimind.shared;

import com.zaxxer.hikari.HikariConfig;
import java.time.Duration;
import java.util.Map;
import org.springframework.core.env.Environment;

/**
 * Prazos do cliente nas conexões de um pool do PostgreSQL. Com eles, a chamada volta mesmo que o
 * servidor pare de responder. Os do banco principal ficam no arquivo de cada papel, em {@code
 * spring.datasource.hikari.data-source-properties}; os dos outros pools passam por aqui.
 *
 * <p>O driver conta segundos inteiros, e nele o zero é espera sem fim. Por isso a fração sobe, e o
 * zero passa como está, para a conferência da subida ({@link DatabaseTimeoutsCheck}) recusar.
 *
 * @param connect abertura do TCP
 * @param socket espera por cada resposta do servidor; fica acima do {@code statement_timeout} do
 *     papel
 * @param login a abertura inteira, com TLS e autenticação
 */
public record PoolTimeouts(Duration connect, Duration socket, Duration login) {

  static final String CONNECT = "connectTimeout";
  static final String SOCKET = "socketTimeout";
  static final String LOGIN = "loginTimeout";
  static final String KEEP_ALIVE = "tcpKeepAlive";

  /**
   * A validação que o pool faz na conexão parada antes de a entregar, nos pools fora de {@code
   * spring.datasource}. Ela soma com a espera por conexão. O limitador tem a dele.
   */
  public static final Duration VALIDATION = Duration.ofSeconds(1);

  /** Os prazos de {@code prefix}, com o padrão do pool para o que faltar. */
  public static PoolTimeouts of(Environment environment, String prefix, PoolTimeouts defaults) {
    return new PoolTimeouts(
        environment.getProperty(prefix + "connect-timeout", Duration.class, defaults.connect),
        environment.getProperty(prefix + "socket-timeout", Duration.class, defaults.socket),
        environment.getProperty(prefix + "login-timeout", Duration.class, defaults.login));
  }

  public void applyTo(HikariConfig pool) {
    pool.addDataSourceProperty(CONNECT, wholeSeconds(connect));
    pool.addDataSourceProperty(SOCKET, wholeSeconds(socket));
    pool.addDataSourceProperty(LOGIN, wholeSeconds(login));
    pool.addDataSourceProperty(KEEP_ALIVE, "true");
  }

  /**
   * Propriedades do driver nas conexões das migrações: abrem com prazo e não têm prazo de socket,
   * porque um índice em tabela grande passa de qualquer um.
   *
   * @param property nome da propriedade de onde o prazo veio, para a recusa
   */
  public static Map<String, String> forMigrations(String property, Duration connect) {
    if (!connect.isPositive()) {
      throw new DatabaseTimeoutsRefusedException(property + " must be greater than zero.");
    }
    return Map.of(CONNECT, wholeSeconds(connect), KEEP_ALIVE, "true");
  }

  private static String wholeSeconds(Duration value) {
    return Long.toString(value.isPositive() ? value.plusNanos(999_999_999).toSeconds() : 0);
  }
}
