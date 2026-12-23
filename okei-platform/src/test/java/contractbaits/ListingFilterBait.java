package contractbaits;

import io.github.okeimind.api.paging.Listing;
import io.github.okeimind.api.paging.ListingFilter;
import io.github.okeimind.api.paging.Page;
import io.github.okeimind.api.paging.PageRequest;
import io.github.okeimind.api.security.RequiresTargetAccount;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Isca de listagem: a lista de endpoints de webhook declara um filtro {@code status} que o contrato
 * não tem.
 */
@RestController
public class ListingFilterBait {

  @GetMapping("/v1/webhook-endpoints")
  @RequiresTargetAccount
  @PreAuthorize("hasAuthority('SCOPE_webhooks:manage')")
  public Page<String> endpoints(
      @Listing(
              resource = "webhook_endpoints",
              acceptsAccountId = true,
              filters = @ListingFilter(name = "status", maxLength = 32))
          PageRequest page) {
    return new Page<>(List.of(), null);
  }
}
