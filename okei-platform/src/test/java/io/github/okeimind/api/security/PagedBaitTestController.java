package io.github.okeimind.api.security;

import io.github.okeimind.api.paging.Listing;
import io.github.okeimind.api.paging.Page;
import io.github.okeimind.api.paging.PageRequest;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.tenancy.TenantContext;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Listagem paginada só de teste, {@code GET /v1/test/paged-baits}, sobre a tabela-isca de tenant,
 * no escopo do ator: credencial de conta, de organização sem conta-alvo ({@code org}) ou com ela.
 */
@TestComponent
@RestController
class PagedBaitTestController {

  static final String RESOURCE = "paged_baits";

  private final TenantContext tenants;
  private final PagedBaitRepository baits;

  PagedBaitTestController(TenantContext tenants, PagedBaitRepository baits) {
    this.tenants = tenants;
    this.baits = baits;
  }

  @GetMapping("/v1/test/paged-baits")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Page<String> list(
      @AuthenticationPrincipal RequestActor actor,
      @Listing(resource = RESOURCE, acceptsAccountId = true) PageRequest page) {
    return tenants.call(actor.scope(), status -> baits.page(page));
  }
}
