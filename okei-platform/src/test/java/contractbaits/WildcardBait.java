package contractbaits;

import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Isca: mapeamentos curinga sob {@code /v1}, que esconderiam qualquer rota não documentada. Ficam
 * sob {@code /v1/attachments} para não engolir as requisições do teste de alias.
 */
@RestController
public class WildcardBait {

  @GetMapping("/v1/attachments/**")
  @PreAuthorize("hasAuthority('SCOPE_files:write')")
  public Map<String, String> any() {
    return Map.of();
  }

  @GetMapping("/v1/attachments/raw/{*path}")
  @PreAuthorize("hasAuthority('SCOPE_files:write')")
  public Map<String, String> captured(@PathVariable String path) {
    return Map.of();
  }
}
