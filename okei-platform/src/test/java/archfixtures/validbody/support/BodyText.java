package archfixtures.validbody.support;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.http.server.ServletServerHttpRequest;

/** Isca: classe de apoio, sem anotação de controller, que lê o corpo da requisição recebida. */
public final class BodyText {

  private BodyText() {}

  public static String of(HttpServletRequest request) throws IOException {
    return request.getReader().readLine();
  }

  /** Isca: a mesma leitura pela requisição do Spring. */
  public static int first(HttpServletRequest request) throws IOException {
    return new ServletServerHttpRequest(request).getBody().read();
  }
}
