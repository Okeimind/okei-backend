package contractbaits;

import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Isca: variável de caminho com nome diferente do contrato ({@code envelopeId} no lugar de id). */
@RestController
public class RenamedVariableBait {

  @GetMapping("/v1/envelopes/{envelopeId}")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  public Map<String, String> read(@PathVariable String envelopeId) {
    return Map.of("id", envelopeId);
  }
}
