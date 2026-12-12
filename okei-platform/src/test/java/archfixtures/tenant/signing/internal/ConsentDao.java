package archfixtures.tenant.signing.internal;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Isca: DAO com {@code JdbcClient} sem {@code TenantScoped}. */
public class ConsentDao {

  private final JdbcClient jdbc;

  public ConsentDao(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }
}
