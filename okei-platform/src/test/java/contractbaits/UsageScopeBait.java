package contractbaits;

import io.github.okeimind.api.paging.Listing;
import io.github.okeimind.api.paging.ListingFilter;
import io.github.okeimind.api.paging.PageRequest;
import java.util.List;
import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Isca de escopo: a consulta de uso declara {@code envelopes:read}, e o contrato declara {@code
 * usage:read}. A listagem declara os parâmetros do contrato, para a isca divergir só no escopo.
 */
@RestController
public class UsageScopeBait {

  @GetMapping("/v1/usage")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  public Map<String, Object> usage(
      @Listing(
              resource = "usage",
              acceptsAccountId = true,
              filters = @ListingFilter(name = "period", maxLength = 7))
          PageRequest page) {
    return Map.of("data", List.of());
  }
}
