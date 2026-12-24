package archfixtures.variablepath.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Isca: o primeiro segmento vem de uma propriedade que não está na lista de exceções. */
@RestController
public class PlaceholderPathController {

  @GetMapping("${qualquer}/x")
  public String property() {
    return "";
  }
}
