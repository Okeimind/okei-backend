package archfixtures.registeredbody.api;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Isca de rota registrada: o parâmetro é aceito, e a classe lê o corpo pela requisição. */
@RestController
public class BodyServletController {

  @PostMapping("/v1/test/qa-body/servlet")
  public int servlet(HttpServletRequest request) throws IOException {
    return request.getInputStream().read();
  }
}
