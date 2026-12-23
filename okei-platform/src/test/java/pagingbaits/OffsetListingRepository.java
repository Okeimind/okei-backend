package pagingbaits;

import io.github.okeimind.api.paging.PageRequest;
import io.github.okeimind.api.paging.PageSql;
import java.util.List;
import java.util.Map;

/** Isca: listagem que pula linhas por posição, no SQL e na lista. */
public class OffsetListingRepository {

  /** Comentário que cita OFFSET não conta: só o código conta. */
  public String sql(PageRequest page) {
    PageSql sql = page.sql("created_at", "id", Map.of());
    return "SELECT id FROM bait ORDER BY " + sql.orderBy() + " offset :skipped " + sql.limit();
  }

  public List<String> cut(List<String> rows, int skipped) {
    return rows.stream().skip(skipped).toList();
  }
}
