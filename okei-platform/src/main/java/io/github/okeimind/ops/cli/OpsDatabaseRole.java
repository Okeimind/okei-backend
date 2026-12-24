package io.github.okeimind.ops.cli;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.springframework.beans.factory.SmartInitializingSingleton;

/**
 * Na subida, confere que a ferramenta conecta como {@code app_ops}. Com qualquer outro papel do
 * banco ({@code app_api}, {@code app_worker}, {@code app_seal}, {@code app_validator}, o migrador
 * ou o administrador), a subida é recusada antes de qualquer comando.
 */
final class OpsDatabaseRole implements SmartInitializingSingleton {

  static final String ROLE = "app_ops";

  private final DataSource dataSource;

  OpsDatabaseRole(DataSource dataSource) {
    this.dataSource = dataSource;
  }

  @Override
  public void afterSingletonsInstantiated() {
    String user;
    try (Connection connection = dataSource.getConnection();
        Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT current_user")) {
      user = result.next() ? result.getString(1) : null;
    } catch (SQLException failure) {
      throw new IllegalStateException("the ops tool could not read its database role");
    }
    if (!ROLE.equals(user)) {
      throw new OpsProfileGuard.OpsProfileRefusedException(
          "Refusing to start: the ops profile connects to the database only as " + ROLE + ".");
    }
  }
}
