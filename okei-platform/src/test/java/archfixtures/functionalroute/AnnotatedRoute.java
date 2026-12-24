package archfixtures.functionalroute;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Controle: rota de controller. */
@RestController
public class AnnotatedRoute {

  @GetMapping("/v1/test/annotated")
  public String annotated() {
    return "";
  }
}
