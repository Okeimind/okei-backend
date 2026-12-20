package contractbaits;

import io.github.okeimind.api.security.RequiresTargetAccount;
import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Isca de conta-alvo: a consulta de subconta, rota da organização, exige conta-alvo no código, e o
 * contrato não a marca.
 */
@RestController
public class TargetAccountBait {

  @GetMapping("/v1/accounts/{id}")
  @RequiresTargetAccount
  @PreAuthorize("hasAuthority('SCOPE_accounts:manage')")
  public Map<String, Object> account(@PathVariable String id) {
    return Map.of("id", id);
  }
}
