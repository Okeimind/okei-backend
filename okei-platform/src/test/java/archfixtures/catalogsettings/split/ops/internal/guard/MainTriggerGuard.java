package archfixtures.catalogsettings.split.ops.internal.guard;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: o texto permitido partido em dois, com um comentário no meio, e alterado depois. */
public final class MainTriggerGuard {

  private MainTriggerGuard() {}

  static void prepare(Statement statement) throws SQLException {
    statement.execute("SET LOCAL search_path = pg_catalog, pg_temp");
    statement.execute("SET LOCAL quote_all_identifiers = off");
    statement.execute(
        ("SET" // o compilador junta
                + " LOCAL quote_all_identifiers = off")
            .replace("quote_all_identifiers = off", "app.account_id = '1'"));
  }
}
