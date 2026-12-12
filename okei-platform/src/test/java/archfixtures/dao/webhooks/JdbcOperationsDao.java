package archfixtures.dao.webhooks;

import org.springframework.jdbc.core.JdbcOperations;

/** Isca: DAO com {@code JdbcOperations} fora de internal e sem {@code TenantScoped}. */
public class JdbcOperationsDao {

  private final JdbcOperations jdbc;

  public JdbcOperationsDao(JdbcOperations jdbc) {
    this.jdbc = jdbc;
  }
}
