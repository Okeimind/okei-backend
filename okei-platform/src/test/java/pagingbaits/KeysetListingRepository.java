package pagingbaits;

import io.github.okeimind.api.paging.PageRequest;
import io.github.okeimind.api.paging.PageSql;
import java.util.Map;

/** Controle: listagem pela comparação de linha; o OFFSET daqui é só comentário. */
public class KeysetListingRepository {

  public String sql(PageRequest page) {
    PageSql sql = page.sql("created_at", "id", Map.of());
    // Sem OFFSET: a página vem da comparação de linha.
    return "SELECT id FROM bait WHERE "
        + sql.where()
        + " ORDER BY "
        + sql.orderBy()
        + " "
        + sql.limit();
  }
}
