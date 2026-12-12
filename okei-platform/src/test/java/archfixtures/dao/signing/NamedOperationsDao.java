package archfixtures.dao.signing;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;

/**
 * Isca: DAO com {@code NamedParameterJdbcOperations} fora de internal e sem {@code TenantScoped}.
 */
public class NamedOperationsDao {

  private final NamedParameterJdbcOperations jdbc;

  public NamedOperationsDao(NamedParameterJdbcOperations jdbc) {
    this.jdbc = jdbc;
  }
}
