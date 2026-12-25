package archfixtures.locktimezone.variable.ops.internal.jobs;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: o texto permitido numa variável, somado a outro comando; só o fonte mostra. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  static final class UtcTransactions {

    void prepare(Statement statement) throws SQLException {
      String zone = "SET LOCAL TIME ZONE 'UTC'";
      statement.execute(zone + "; RESET ROLE");
    }
  }
}
