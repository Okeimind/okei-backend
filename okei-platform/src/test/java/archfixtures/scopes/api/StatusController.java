package archfixtures.scopes.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Cumpre a regra: fora da {@code /v1}, a regra do escopo não se aplica. */
@RestController
public class StatusController {

  @GetMapping("/status")
  public String status() {
    return "";
  }
}
