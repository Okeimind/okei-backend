package io.github.okeimind.shared;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * Conta os empréstimos de conexão que deram certo e os que falharam, para ver um laço seguir. Quem
 * pede a segunda conexão terminou a chamada da primeira.
 */
final class RoundCounter extends DelegatingDataSource {

  private final AtomicLong succeeded = new AtomicLong();
  private final AtomicLong failed = new AtomicLong();

  RoundCounter(DataSource target) {
    super(target);
  }

  @Override
  public Connection getConnection() throws SQLException {
    try {
      Connection connection = super.getConnection();
      succeeded.incrementAndGet();
      return connection;
    } catch (SQLException e) {
      failed.incrementAndGet();
      throw e;
    }
  }

  long succeeded() {
    return succeeded.get();
  }

  long failed() {
    return failed.get();
  }
}
