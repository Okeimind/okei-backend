package contractbaits;

import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Isca: rota sem método declarado, que responderia a qualquer método. */
@RestController
public class AnyMethodBait {

  @RequestMapping("/v1/accounts/{id}/deactivate")
  @PreAuthorize("hasAuthority('SCOPE_accounts:manage')")
  public Map<String, String> deactivate() {
    return Map.of();
  }
}
