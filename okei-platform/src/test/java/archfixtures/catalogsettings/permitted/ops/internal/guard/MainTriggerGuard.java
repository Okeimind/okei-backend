package archfixtures.catalogsettings.permitted.ops.internal.guard;

import java.sql.SQLException;
import java.sql.Statement;

/** Conforme: os dois ajustes, com o texto exato. */
public final class MainTriggerGuard {

  private MainTriggerGuard() {}

  static void prepare(Statement statement) throws SQLException {
    statement.execute("SET LOCAL search_path = pg_catalog, pg_temp");
    statement.execute("SET LOCAL quote_all_identifiers = off");
  }
}
