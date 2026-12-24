package archfixtures.registeredbody.api;

import io.github.okeimind.api.BinaryBody;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Iscas: duas rotas binárias no mesmo método e caminho, e uma que aceita todo método. */
@RestController
@RequestMapping("/v1/test/binary-variants")
public class BinaryVariantsController {

  @PostMapping(path = "/{id}/twin", headers = "X-Part=first")
  public String first(@PathVariable("id") String id, BinaryBody body) {
    return "";
  }

  @PostMapping(path = "/{id}/twin", headers = "X-Part=second")
  public String second(@PathVariable("id") String id, BinaryBody body) {
    return "";
  }

  @RequestMapping("/{id}/every-method")
  public String everyMethod(@PathVariable("id") String id, BinaryBody body) {
    return "";
  }
}
