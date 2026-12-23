package archfixtures.idempotentpost.signing.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;

/** {@code POST} fora da {@code /v1}: fora da regra. */
@Controller
public class SigningPageController {

  @PostMapping("/s/{token}/consent")
  public String consent() {
    return "";
  }

  /** Começa com {@code /v1} no texto, mas não fica sob {@code /v1/}. */
  @PostMapping("/v10/consent")
  public String other() {
    return "";
  }
}
