package archfixtures.validbody.api;

import archfixtures.validbody.support.BodyText;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Repassa a requisição a uma classe de apoio, que é quem lê o corpo. */
@RestController
public class ForwardingController {

  @PostMapping("/v1/forwarded")
  public String forward(HttpServletRequest request) throws IOException {
    return BodyText.of(request);
  }
}
