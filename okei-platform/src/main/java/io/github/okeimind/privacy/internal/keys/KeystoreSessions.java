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
 */
final class KeystoreSessions {

  private KeystoreSessions() {}

  static Connection open(DataSource dataSource, Duration lockTimeout) throws SQLException {
    Connection connection = dataSource.getConnection();
    try (Statement statement = connection.createStatement()) {
      statement.execute("SET lock_timeout = '" + lockTimeout.toMillis() + "ms'");
    } catch (SQLException | RuntimeException e) {
      connection.close();
      throw e;
    }
    return connection;
  }
}
