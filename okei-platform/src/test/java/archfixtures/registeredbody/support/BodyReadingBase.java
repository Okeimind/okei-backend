package archfixtures.registeredbody.support;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;

/** Superclasse de controller que lê o corpo da requisição. */
public abstract class BodyReadingBase {

  protected int firstByte(HttpServletRequest request) throws IOException {
    return request.getInputStream().read();
  }
}
