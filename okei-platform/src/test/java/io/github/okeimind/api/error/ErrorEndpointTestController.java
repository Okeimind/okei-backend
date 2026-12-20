package io.github.okeimind.api.error;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Controller só de teste que chama {@code sendError} com o status do caminho. */
@TestComponent
@RestController
class ErrorEndpointTestController {

  @GetMapping("/test/error-endpoint/send-error/{status}")
  void sendError(@PathVariable int status, HttpServletResponse response) throws IOException {
    response.sendError(status);
  }
}
