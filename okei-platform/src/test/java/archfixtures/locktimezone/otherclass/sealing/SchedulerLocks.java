package archfixtures.locktimezone.otherclass.sealing;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: o texto permitido numa classe de mesmo nome, noutro pacote. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  static final class UtcTransactions {

    void prepare(Statement statement) throws SQLException {
      statement.execute("SET LOCAL TIME ZONE 'UTC'");
    }
  }
}
