package archfixtures.locktimezone.otherclass.ops.internal.jobs;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: o texto permitido noutra classe do mesmo pacote. */
public final class OtherLocks {

  private OtherLocks() {}

  static final class UtcTransactions {

    void prepare(Statement statement) throws SQLException {
      statement.execute("SET LOCAL TIME ZONE 'UTC'");
    }
  }
}
