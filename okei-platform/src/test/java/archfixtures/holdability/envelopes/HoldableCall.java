package archfixtures.holdability.envelopes;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;

/** Isca: prepara chamada com holdability. */
public class HoldableCall {

  public CallableStatement prepare(Connection connection) throws SQLException {
    return connection.prepareCall(
        "{call f()}",
        ResultSet.TYPE_FORWARD_ONLY,
        ResultSet.CONCUR_READ_ONLY,
        ResultSet.HOLD_CURSORS_OVER_COMMIT);
  }
}
