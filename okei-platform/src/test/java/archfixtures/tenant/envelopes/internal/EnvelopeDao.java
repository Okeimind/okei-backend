package archfixtures.tenant.envelopes.internal;

import org.springframework.jdbc.core.JdbcTemplate;

/** Isca: DAO com {@code JdbcTemplate} sem {@code TenantScoped}. */
public class EnvelopeDao {

  private final JdbcTemplate jdbc;

  public EnvelopeDao(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }
}
