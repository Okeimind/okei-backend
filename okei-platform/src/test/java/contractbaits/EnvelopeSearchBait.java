package contractbaits;

import java.util.List;
import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Isca da busca de envelopes, {@code GET /v1/envelopes}: serve ao teste de alias por barra final e
 * por extensão, que precisam responder 404.
 */
@RestController
public class EnvelopeSearchBait {

  @GetMapping("/v1/envelopes")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  public Map<String, Object> search(@RequestParam("external_reference") String reference) {
    return Map.of("data", List.of());
  }
}
