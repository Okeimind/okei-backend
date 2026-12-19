package contractbaits;

import java.util.List;
import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Isca de escopo: a consulta de uso declara {@code envelopes:read}, e o contrato declara {@code
 * usage:read}.
 */
@RestController
public class UsageScopeBait {

  @GetMapping("/v1/usage")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  public Map<String, Object> usage() {
    return Map.of("data", List.of());
  }
}
