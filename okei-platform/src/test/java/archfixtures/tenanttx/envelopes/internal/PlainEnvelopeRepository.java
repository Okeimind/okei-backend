package archfixtures.tenanttx.envelopes.internal;

import io.github.okeimind.tenancy.TenantScoped;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** Cumpre a regra: repositório de tenant que roda na transação de quem chama. */
public class PlainEnvelopeRepository implements TenantScoped {

  private final JdbcTemplate jdbc;

  public PlainEnvelopeRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  public int count() {
    Integer count = jdbc.queryForObject("SELECT count(*) FROM envelope", Integer.class);
    return count == null ? 0 : count;
  }
}
