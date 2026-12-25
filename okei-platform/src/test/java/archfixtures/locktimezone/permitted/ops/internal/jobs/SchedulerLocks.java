package archfixtures.locktimezone.permitted.ops.internal.jobs;

import java.sql.SQLException;
import java.sql.Statement;

/** A forma permitida: o texto exato, uma vez, na classe da trava. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  static final class UtcTransactions {

    void prepare(Statement statement) throws SQLException {
      statement.execute("SET LOCAL TIME ZONE 'UTC'");
    }
  }
}
