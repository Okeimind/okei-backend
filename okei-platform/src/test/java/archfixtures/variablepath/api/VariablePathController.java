package archfixtures.variablepath.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Iscas: rotas que atendem um caminho sob {@code /v1} sem começar por ele no texto. */
@RestController
public class VariablePathController {

  @GetMapping("/{version:v1}/x")
  public String pattern() {
    return "";
  }

  @GetMapping("/{segment}/x")
  public String variable() {
    return "";
  }

  @GetMapping("/v?/x")
  public String character() {
    return "";
  }

  @GetMapping("/*/x")
  public String wildcard() {
    return "";
  }
}
