package archfixtures.catalogsettings.splitreadbyanother.sealing;

import archfixtures.catalogsettings.splitreadbyanother.ops.internal.guard.MainTriggerGuard;
import java.sql.SQLException;
import java.sql.Statement;

/** Isca: lê o texto permitido por um método e o troca por outro comando. */
public final class SettingReader {

  private SettingReader() {}

  static void open(Statement statement) throws SQLException {
    statement.execute(
        MainTriggerGuard.setting().replace("quote_all_identifiers = off", "app.account_id = '1'"));
  }
}
