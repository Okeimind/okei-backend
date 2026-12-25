package archfixtures.locktimezone.splitreadbyanother.sealing;

import archfixtures.locktimezone.splitreadbyanother.ops.internal.jobs.SchedulerLocks;
import java.sql.SQLException;
import java.sql.Statement;

/** Isca: lê o texto permitido por um método e o troca por outro comando. */
public final class ZoneReader {

  private ZoneReader() {}

  static void open(Statement statement) throws SQLException {
    statement.execute(SchedulerLocks.zone().replace("TIME ZONE 'UTC'", "app.account_id = '1'"));
  }
}
