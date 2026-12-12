package archfixtures.holdability.envelopes;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** Isca: cria comando com holdability. */
public class HoldableStatementCreator {

  public Statement create(Connection connection) throws SQLException {
    return connection.createStatement(
        ResultSet.TYPE_FORWARD_ONLY,
        ResultSet.CONCUR_READ_ONLY,
        ResultSet.HOLD_CURSORS_OVER_COMMIT);
  }
}
