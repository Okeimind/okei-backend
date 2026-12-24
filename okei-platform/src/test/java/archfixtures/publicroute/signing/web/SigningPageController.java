package archfixtures.publicroute.signing.web;

import io.github.okeimind.shared.PublicRouteClass;
import io.github.okeimind.shared.PublicRouteLimit;
import io.github.okeimind.shared.PublicRouteLimitExempt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Rotas da página: com a classe, isenta com motivo e as que faltam com a regra. */
@RestController
public class SigningPageController {

  @PublicRouteLimit(PublicRouteClass.TOKEN_AND_OTP)
  @PostMapping("/s/session")
  public String exchange() {
    return "";
  }

  @PublicRouteLimitExempt(reason = "Só redireciona para a página estática.")
  @GetMapping("/s")
  public String page() {
    return "";
  }

  @PostMapping("/s/sign")
  public String forgotten() {
    return "";
  }

  @PublicRouteLimitExempt(reason = " ")
  @GetMapping("/s/document")
  public String withoutReason() {
    return "";
  }

  @PublicRouteLimit(PublicRouteClass.SIGN)
  @PublicRouteLimitExempt(reason = "Duas declarações.")
  @PostMapping("/s/refuse")
  public String both() {
    return "";
  }

  /** Sem rota: fora da regra. */
  public String helper() {
    return "";
  }
}
