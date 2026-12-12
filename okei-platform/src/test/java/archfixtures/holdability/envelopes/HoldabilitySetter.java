package archfixtures.holdability.envelopes;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;

/** Isca: deixa os cursores da conexão abertos depois do commit. */
public class HoldabilitySetter {

  public void keepCursors(Connection connection) throws SQLException {
    connection.setHoldability(ResultSet.HOLD_CURSORS_OVER_COMMIT);
  }
}
