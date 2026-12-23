package contractbaits;

import io.github.okeimind.api.paging.Page;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Isca de listagem: a lista de credenciais lê {@code limit} solto, sem declarar a listagem. */
@RestController
public class UndeclaredListingBait {

  @GetMapping("/v1/credentials")
  @PreAuthorize("hasAuthority('SCOPE_credentials:manage')")
  public Page<String> credentials(@RequestParam(name = "limit", required = false) String limit) {
    return new Page<>(List.of(), null);
  }
}
