package archfixtures.locktimezone.othervalue.ops.internal.jobs;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: outro fuso, com o mesmo tamanho do permitido. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  static final class UtcTransactions {

    void prepare(Statement statement) throws SQLException {
      statement.execute("SET LOCAL TIME ZONE 'CET'");
    }
  }
}
