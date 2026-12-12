package archfixtures.statepurity.envelopes.internal;

import java.sql.Connection;
import java.sql.SQLException;

public class ConnectionBridge {

  public boolean closed(Connection connection) throws SQLException {
    return connection.isClosed();
  }
}
