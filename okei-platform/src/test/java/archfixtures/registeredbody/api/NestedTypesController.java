package archfixtures.registeredbody.api;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Isca com tipos aninhados que voltam à própria classe: um enum, que leva às classes do JDK, e uma
 * classe que estende a que a contém. A leitura do corpo está na segunda.
 */
@RestController
public class NestedTypesController {

  /** Enum dentro do controller, como um filtro de situação. */
  public enum State {
    OPEN,
    CLOSED
  }

  @PostMapping("/v1/test/qa-body/nested-types")
  public int nestedTypes(HttpServletRequest request) throws IOException {
    return new Narrow().read(request);
  }

  /** Estende a classe que a contém, e a busca pelas classes volta ao começo. */
  static class Narrow extends NestedTypesController {

    int read(HttpServletRequest request) throws IOException {
      return request.getInputStream().read();
    }
  }
}
