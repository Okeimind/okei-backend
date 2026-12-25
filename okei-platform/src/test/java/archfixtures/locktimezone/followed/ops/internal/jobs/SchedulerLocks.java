package archfixtures.locktimezone.followed.ops.internal.jobs;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: outro comando depois do texto permitido, na mesma string. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  static final class UtcTransactions {

    void prepare(Statement statement) throws SQLException {
      statement.execute("SET LOCAL TIME ZONE 'UTC'; SET LOCAL ROLE app_migrator");
    }
  }
}
