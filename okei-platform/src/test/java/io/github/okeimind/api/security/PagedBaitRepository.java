package io.github.okeimind.api.security;

import io.github.okeimind.api.paging.Page;
import io.github.okeimind.api.paging.PagePosition;
import io.github.okeimind.api.paging.PageRequest;
import io.github.okeimind.api.paging.PageSql;
import io.github.okeimind.tenancy.TenantScoped;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Repositório só de teste da listagem paginada da tabela-isca {@code paging_test.tenant_page_bait},
 * na forma que um repositório de listagem real usa o {@link PageSql}.
 */
public class PagedBaitRepository implements TenantScoped {

  private final NamedParameterJdbcTemplate jdbc;

  public PagedBaitRepository(DataSource dataSource) {
    this.jdbc = new NamedParameterJdbcTemplate(dataSource);
  }

  /** Uma linha da isca. */
  record Row(UUID id, OffsetDateTime createdAt, String label) {
    PagePosition position() {
      return new PagePosition(createdAt.toInstant(), id);
    }
  }

  /** A página dos rótulos visíveis no escopo. */
  public Page<String> page(PageRequest request) {
    PageSql sql = request.sql("created_at", "id", Map.of());
    return request
        .page(
            jdbc.query(
                "SELECT id, created_at, label FROM paging_test.tenant_page_bait WHERE "
                    + sql.where()
                    + " ORDER BY "
                    + sql.orderBy()
                    + " "
                    + sql.limit(),
                sql.parameters(),
                (rows, number) ->
                    new Row(
                        rows.getObject("id", UUID.class),
                        rows.getObject("created_at", OffsetDateTime.class),
                        rows.getString("label"))),
            Row::position)
        .map(Row::label);
  }
}
