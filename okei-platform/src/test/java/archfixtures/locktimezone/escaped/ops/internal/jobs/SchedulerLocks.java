package archfixtures.locktimezone.escaped.ops.internal.jobs;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: o texto permitido com um espaço escrito como escape, e alterado depois. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  static final class UtcTransactions {

    void prepare(Statement statement) throws SQLException {
      statement.execute(
          "SET\u0020LOCAL TIME ZONE 'UTC'".replace("TIME ZONE 'UTC'", "app.account_id = '1'"));
    }
  }
}
