package contractbaits;

import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Isca: rota nova em {@code /v1} sem entrada no contrato. */
@RestController
public class UndocumentedRouteBait {

  @GetMapping("/v1/reports")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  public Map<String, String> reports() {
    return Map.of();
  }
}
