package archfixtures.publicroute.validator.web;

import io.github.okeimind.shared.PublicRouteClass;
import io.github.okeimind.shared.PublicRouteLimit;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

/** Rotas do validador: a consulta com a classe e o envio sem ela. */
@Controller
public class ValidatorController {

  @PublicRouteLimit(PublicRouteClass.VALIDATE_BY_CODE)
  @GetMapping("/validate/{code}")
  public String byCode() {
    return "";
  }

  @PostMapping("/validate")
  public String byFile() {
    return "";
  }
}
