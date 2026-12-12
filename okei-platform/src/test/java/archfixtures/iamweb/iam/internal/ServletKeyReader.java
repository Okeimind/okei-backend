package archfixtures.iamweb.iam.internal;

import jakarta.servlet.http.HttpServletRequest;

public class ServletKeyReader {
  String read(HttpServletRequest request) {
    return request.getHeader("Authorization");
  }
}
