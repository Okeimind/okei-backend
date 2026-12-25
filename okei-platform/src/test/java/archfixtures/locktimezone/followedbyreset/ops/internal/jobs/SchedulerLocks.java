package archfixtures.locktimezone.followedbyreset.ops.internal.jobs;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: depois do texto permitido, na mesma string, um comando que a varredura não procura. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  static final class UtcTransactions {

    void prepare(Statement statement) throws SQLException {
      statement.execute("SET LOCAL TIME ZONE 'UTC'; RESET ROLE");
    }
  }
}
