package contractbaits;

import io.github.okeimind.api.paging.Listing;
import io.github.okeimind.api.paging.Page;
import io.github.okeimind.api.paging.PageRequest;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Isca de listagem: a lista de subcontas declara a listagem e lê um filtro {@code status} por
 * {@code @RequestParam}, fora da declaração e fora do contrato.
 */
@RestController
public class RequestParamListingBait {

  @GetMapping("/v1/accounts")
  @PreAuthorize("hasAuthority('SCOPE_accounts:manage')")
  public Page<String> accounts(
      @Listing(resource = "accounts") PageRequest page,
      @RequestParam(name = "status", required = false) @Nullable String status) {
    return new Page<>(List.of(), null);
  }
}
