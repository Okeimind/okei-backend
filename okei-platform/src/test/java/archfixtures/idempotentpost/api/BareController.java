package archfixtures.idempotentpost.api;

import io.github.okeimind.idempotency.Idempotent;
import org.springframework.web.bind.annotation.RestController;

/** Sem caminho na classe: a {@code /v1} vem só da anotação composta do método. */
@RestController
public class BareController {

  /** Isca: caminho no alias {@code route}. */
  @PostRoute(route = "/v1/bare/aliased")
  public String aliased() {
    return "";
  }

  /** Isca: composta de dois níveis. */
  @DeepPost("/v1/bare/deep")
  public String deep() {
    return "";
  }

  @DeepPost("/v1/bare/declared")
  @Idempotent(resource = "bare")
  public String declared() {
    return "";
  }

  /** Fora da {@code /v1}. */
  @PostRoute(route = "/internal/aliased")
  public String outside() {
    return "";
  }
}
