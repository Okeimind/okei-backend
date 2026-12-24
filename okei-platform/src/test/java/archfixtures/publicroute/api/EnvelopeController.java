package archfixtures.publicroute.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Rota da API, limitada por credencial: fora da regra. */
@RestController
public class EnvelopeController {

  @GetMapping("/v1/envelopes")
  public String list() {
    return "";
  }
}
