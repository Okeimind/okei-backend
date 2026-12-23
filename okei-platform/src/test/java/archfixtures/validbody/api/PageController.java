package archfixtures.validbody.api;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * Isca: controller de página, fora da {@code /v1}, com corpo sem {@code @Valid}. A regra vale para
 * todo controller, em qualquer caminho.
 */
@Controller
public class PageController {

  @PostMapping("/s/{token}/answers")
  public String answer(@RequestBody String answer) {
    return answer;
  }
}
