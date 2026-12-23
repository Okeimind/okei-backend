package archfixtures.idempotentpost.api;

import io.github.okeimind.idempotency.IdempotencyExempt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * Controller com o caminho e o método só na classe: os métodos herdam a {@code /v1} e o {@code
 * POST} dela.
 */
@RestController
@RequestMapping(path = "/v1/webhooks", method = RequestMethod.POST)
public class RootController {

  /** Isca: o {@code POST} vem da classe. */
  @RequestMapping("/test")
  public String test() {
    return "";
  }

  /** Isca: o caminho vem da classe. */
  @PostMapping
  public String create() {
    return "";
  }

  /** Isca: {@code GET} no método e {@code POST} na classe; o Spring liga os dois. */
  @GetMapping("/stats")
  public String stats() {
    return "";
  }

  /** Isento listado no teste, com motivo diferente do anotado: isca. */
  @PostMapping("/verify")
  @IdempotencyExempt(reason = "Confere a assinatura do webhook.")
  public String verify() {
    return "";
  }
}
