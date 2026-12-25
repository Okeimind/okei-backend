package archfixtures.locktimezone.repeated.ops.internal.jobs;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: o texto permitido duas vezes; a classe compilada guarda a string uma vez só. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  static final class UtcTransactions {

    void prepare(Statement statement) throws SQLException {
      statement.execute("SET LOCAL TIME ZONE 'UTC'");
      statement.execute("SET LOCAL TIME ZONE 'UTC'");
    }
  }
}
