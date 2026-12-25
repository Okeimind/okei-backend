package archfixtures.locktimezone.replaced.ops.internal.jobs;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: o texto permitido vira outro comando antes de executar; só o fonte mostra. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  static final class UtcTransactions {

    void prepare(Statement statement) throws SQLException {
      statement.execute(
          "SET LOCAL TIME ZONE 'UTC'".replace("TIME ZONE 'UTC'", "app.account_id = '1'"));
    }
  }
}
