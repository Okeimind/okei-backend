package archfixtures.functionalroute;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.HttpRequestHandler;

/** Isca: tratador que o Spring liga ao caminho pelo nome do bean. */
@Component("/v1/test/by-bean-name")
public class OwnHttpRequestHandler implements HttpRequestHandler {

  @Override
  public void handleRequest(HttpServletRequest request, HttpServletResponse response) {
    response.setStatus(204);
  }
}
