package archfixtures.scopes.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Isca: caminho da {@code /v1} só no método, sem declaração de escopo. */
@RestController
public class UsageController {

  @GetMapping("/v1/usage")
  public String usage() {
    return "";
  }
}
