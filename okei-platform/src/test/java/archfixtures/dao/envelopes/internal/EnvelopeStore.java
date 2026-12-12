package archfixtures.dao.envelopes.internal;

import io.github.okeimind.tenancy.TenantScoped;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** Cumpre as regras: DAO em internal que implementa {@code TenantScoped}. */
public class EnvelopeStore implements TenantScoped {

  private final NamedParameterJdbcTemplate jdbc;

  public EnvelopeStore(NamedParameterJdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }
}
