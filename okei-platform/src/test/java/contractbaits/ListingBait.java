package contractbaits;

import io.github.okeimind.api.paging.Listing;
import io.github.okeimind.api.paging.Page;
import io.github.okeimind.api.paging.PageRequest;
import io.github.okeimind.api.security.RequiresTargetAccount;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Controle de listagem: o log de entregas declara exatamente os parâmetros do contrato. */
@RestController
public class ListingBait {

  @GetMapping("/v1/webhook-endpoints/{id}/deliveries")
  @RequiresTargetAccount
  @PreAuthorize("hasAuthority('SCOPE_webhooks:manage')")
  public Page<String> deliveries(
      @PathVariable String id,
      @Listing(resource = "webhook_deliveries", acceptsAccountId = true) PageRequest page) {
    return new Page<>(List.of(), null);
  }
}
