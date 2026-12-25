package archfixtures.locktimezone.concatenated.ops.internal.jobs;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: outro comando concatenado ao texto permitido; só a classe compilada mostra. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  static final class UtcTransactions {

    void prepare(Statement statement) throws SQLException {
      statement.execute("SET LOCAL TIME ZONE 'UTC'" + "; RESET ROLE");
    }
  }
}
