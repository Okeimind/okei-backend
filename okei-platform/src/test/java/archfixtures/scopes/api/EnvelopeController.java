package archfixtures.scopes.api;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Controller da {@code /v1} com métodos que cumprem e que não cumprem a regra do escopo. */
@RestController
@RequestMapping("/v1/envelopes")
public class EnvelopeController {

  @GetMapping
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  public String list() {
    return helper();
  }

  /** Isca: sem declaração de escopo. */
  @PostMapping
  public String create() {
    return "";
  }

  /** Isca: autorização que não é escopo de API. */
  @DeleteMapping("/{id}")
  @PreAuthorize("isAuthenticated()")
  public String remove() {
    return "";
  }

  /** Isca: escopo somado a outra condição que pode liberar sem ele. */
  @PatchMapping("/{id}")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write') or true")
  public String rename() {
    return "";
  }

  /** Não é método de rota. */
  public String helper() {
    return "";
  }
}
