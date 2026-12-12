package archfixtures.holdability.envelopes;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** Isca: prepara comando com holdability. */
public class HoldablePreparedStatement {

  public PreparedStatement prepare(Connection connection) throws SQLException {
    return connection.prepareStatement(
        "SELECT 1",
        ResultSet.TYPE_FORWARD_ONLY,
        ResultSet.CONCUR_READ_ONLY,
        ResultSet.HOLD_CURSORS_OVER_COMMIT);
  }
}
