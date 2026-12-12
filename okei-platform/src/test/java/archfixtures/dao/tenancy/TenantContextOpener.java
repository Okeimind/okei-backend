package archfixtures.dao.tenancy;

import javax.sql.DataSource;

/**
 * Cumpre as regras: usa só {@code DataSource}, como a classe do {@code tenancy} que abre o contexto
 * de tenant, e não é repositório.
 */
public class TenantContextOpener {

  private final DataSource dataSource;

  public TenantContextOpener(DataSource dataSource) {
    this.dataSource = dataSource;
  }
}
