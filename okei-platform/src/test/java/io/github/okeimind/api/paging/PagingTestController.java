package io.github.okeimind.api.paging;

import java.util.Map;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Listagens só de teste, em {@code /v1/test/paging}, sobre a {@link MemoryRows}: a mesma fonte com
 * duas listagens de recursos diferentes, uma na ordem crescente, uma aninhada com variável de
 * caminho e uma sem a anotação. Existe só no perfil {@code api}, como os controllers da {@code /v1}
 * de produção.
 */
@TestComponent
@Profile("api")
@RestController
@RequestMapping("/v1/test/paging")
class PagingTestController {

  static final int REFERENCE_MAX = 255;

  private final MemoryRows rows;

  PagingTestController(MemoryRows rows) {
    this.rows = rows;
  }

  @GetMapping("/items")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Page<Map<String, Object>> items(
      @Listing(
              resource = "test_items",
              acceptsAccountId = true,
              filters = @ListingFilter(name = "external_reference", maxLength = REFERENCE_MAX))
          PageRequest page) {
    return page.page(rows.query(page), MemoryRows.Row::position).map(MemoryRows.Row::view);
  }

  @GetMapping("/others")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Page<Map<String, Object>> others(
      @Listing(
              resource = "test_others",
              acceptsAccountId = true,
              filters = @ListingFilter(name = "external_reference", maxLength = REFERENCE_MAX))
          PageRequest page) {
    return page.page(rows.query(page), MemoryRows.Row::position).map(MemoryRows.Row::view);
  }

  @GetMapping("/oldest")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Page<Map<String, Object>> oldest(
      @Listing(
              resource = "test_items_oldest",
              direction = Direction.OLDEST_FIRST,
              acceptsAccountId = true,
              filters = @ListingFilter(name = "external_reference", maxLength = REFERENCE_MAX))
          PageRequest page) {
    return page.page(rows.query(page), MemoryRows.Row::position).map(MemoryRows.Row::view);
  }

  @GetMapping("/groups/{group}/items")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Page<Map<String, Object>> groupItems(
      @PathVariable String group,
      @Listing(resource = "test_group_items", acceptsAccountId = true) PageRequest page) {
    return page.page(rows.query(page), MemoryRows.Row::position).map(MemoryRows.Row::view);
  }

  @GetMapping("/undeclared")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Page<Map<String, Object>> undeclared(PageRequest page) {
    return page.page(rows.query(page), MemoryRows.Row::position).map(MemoryRows.Row::view);
  }
}
