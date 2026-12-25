package archfixtures.locktimezone.othernested.ops.internal.jobs;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: o texto permitido noutra classe aninhada; só a classe compilada mostra. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  static final class OtherTransactions {

    void prepare(Statement statement) throws SQLException {
      statement.execute("SET LOCAL TIME ZONE 'UTC'");
    }
  }
}
