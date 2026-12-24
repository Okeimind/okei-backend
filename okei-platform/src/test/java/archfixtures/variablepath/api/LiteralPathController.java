package archfixtures.variablepath.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Controles: o primeiro segmento é texto fixo; a variável só vem depois. */
@RestController
public class LiteralPathController {

  @GetMapping("/v1/x")
  public String api() {
    return "";
  }

  @GetMapping("/s/{token}")
  public String page() {
    return "";
  }
}
