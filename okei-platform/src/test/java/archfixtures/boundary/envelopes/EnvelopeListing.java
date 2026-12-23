package archfixtures.boundary.envelopes;

import archfixtures.boundary.api.paging.PageSql;

/** Conforme: monta a listagem com o SQL de página do subpacote público da api. */
public class EnvelopeListing {
  public String where(PageSql sql) {
    return sql.where();
  }
}
