package archfixtures.registeredbody.api;

import io.github.okeimind.api.BinaryBody;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Rota de corpo binário: controle quando está na lista de operações binárias, isca fora dela. */
@RestController
public class BinaryBodyController {

  @PostMapping("/v1/test/binary/{id}/content")
  public String upload(@PathVariable("id") String id, BinaryBody body) {
    return "";
  }
}
