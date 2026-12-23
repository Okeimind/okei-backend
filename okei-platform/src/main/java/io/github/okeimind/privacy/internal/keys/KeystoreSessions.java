package io.github.okeimind.privacy.internal.keys;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import javax.sql.DataSource;

/**
 * Conexões do {@code ks_maintainer} com {@code lock_timeout}. Toda leitura e gravação da rodada
 * (catálogo, estado e reescrita) usa o mesmo prazo: uma sessão que segura uma partição ou a tabela
 * de estado em {@code ACCESS EXCLUSIVE} faz o comando falhar com 55P03 em vez de parar a rodada.
 *
 * <p>A sessão também fixa o {@code search_path} em {@code pg_catalog, pg_temp}. O padrão ({@code
 * "$user", public}) deixa um operador ou uma função criada em {@code public} pelo dono tomar o
 * lugar do de {@code pg_catalog} quando os tipos pedem conversão, e a consulta da verificação
 * passaria a responder o que o dono quiser. Por isso todo nome de tabela das consultas vem com o
 * esquema.
 */
final class KeystoreSessions {

  /** O {@code search_path} da sessão: sem {@code public}. */
  static final String SEARCH_PATH = "SET search_path = pg_catalog, pg_temp";

  private KeystoreSessions() {}

  static Connection open(DataSource dataSource, Duration lockTimeout) throws SQLException {
    Connection connection = dataSource.getConnection();
    try (Statement statement = connection.createStatement()) {
      statement.execute("SET lock_timeout = '" + lockTimeout.toMillis() + "ms'");
      statement.execute(SEARCH_PATH);
    } catch (SQLException | RuntimeException e) {
      connection.close();
      throw e;
    }
    return connection;
  }
}
