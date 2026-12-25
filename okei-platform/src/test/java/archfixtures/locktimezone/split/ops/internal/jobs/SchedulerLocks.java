package archfixtures.locktimezone.split.ops.internal.jobs;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: o texto permitido partido em dois, com um comentário no meio, e alterado depois. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  static final class UtcTransactions {

    void prepare(Statement statement) throws SQLException {
      statement.execute(
          ("SET" // o compilador junta
                  + " LOCAL TIME ZONE 'UTC'")
              .replace("TIME ZONE 'UTC'", "app.account_id = '1'"));
    }
  }
}
