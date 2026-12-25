package archfixtures.catalogsettings.othervalue.ops.internal.guard;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: outro caminho, com o mesmo tamanho do permitido. */
public final class MainTriggerGuard {

  private MainTriggerGuard() {}

  static void prepare(Statement statement) throws SQLException {
    statement.execute("SET LOCAL search_path = public, pg_catalog ");
    statement.execute("SET LOCAL quote_all_identifiers = off");
  }
}
