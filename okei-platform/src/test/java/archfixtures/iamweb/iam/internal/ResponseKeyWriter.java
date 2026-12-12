package archfixtures.iamweb.iam.internal;

import org.springframework.http.HttpStatus;

public class ResponseKeyWriter {
  int unauthorized() {
    return HttpStatus.UNAUTHORIZED.value();
  }
}
