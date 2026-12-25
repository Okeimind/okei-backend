package archfixtures.strictbody;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Controle: fora da {@code /v1}, a regra não vale. */
@RestController
public class OtherPathController {

  @PostMapping("/pages/report")
  public String report(@Valid @RequestBody AnnotatedBodyController.Report body) {
    return "";
  }
}
