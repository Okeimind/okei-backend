package archfixtures.holdability.envelopes;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** Cumpre a regra: cria comandos sem holdability e só lê a holdability da conexão. */
public class PlainStatements {

  public Statement create(Connection connection) throws SQLException {
    return connection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
  }

  public PreparedStatement prepare(Connection connection) throws SQLException {
    return connection.prepareStatement("SELECT 1");
  }

  public PreparedStatement prepareScrollable(Connection connection) throws SQLException {
    return connection.prepareStatement(
        "SELECT 1", ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY);
  }

  public int holdability(Connection connection) throws SQLException {
    return connection.getHoldability();
  }
}
