package archfixtures.catalogsettings.otherclass.ops.internal.guard;

import java.sql.SQLException;
import java.sql.Statement;

/** Isca: o texto permitido em outra classe do pacote. */
public final class OtherGuard {

  private OtherGuard() {}

  static void prepare(Statement statement) throws SQLException {
    statement.execute("SET LOCAL search_path = pg_catalog, pg_temp");
    statement.execute("SET LOCAL quote_all_identifiers = off");
  }
}
