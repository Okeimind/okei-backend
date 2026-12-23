package archfixtures.idempotentpost.api;

import io.github.okeimind.idempotency.Idempotent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

/** A {@code /v1} vem do estereótipo da classe. */
@V1Api
public class ThingController {

  /** Isca: o caminho do estereótipo põe o método na {@code /v1}. */
  @PostMapping("/import")
  public String importThings() {
    return "";
  }

  @PostMapping
  @Idempotent(resource = "thing")
  public String create() {
    return "";
  }

  @GetMapping
  public String list() {
    return "";
  }
}
