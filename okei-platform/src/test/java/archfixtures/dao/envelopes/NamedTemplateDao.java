package archfixtures.dao.envelopes;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** Isca: DAO com {@code NamedParameterJdbcTemplate} fora de internal e sem {@code TenantScoped}. */
public class NamedTemplateDao {

  private final NamedParameterJdbcTemplate jdbc;

  public NamedTemplateDao(NamedParameterJdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }
}
