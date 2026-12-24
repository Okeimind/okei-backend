package archfixtures.validbody.api;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Iscas: corpo lido à mão pela requisição, uma por método dela e uma numa classe aninhada. */
@RestController
@RequestMapping("/v1/readers")
public class RequestReaderController {

  @PostMapping("/stream")
  public int stream(HttpServletRequest request) throws IOException {
    return request.getInputStream().read();
  }

  @PostMapping("/text")
  public String text(HttpServletRequest request) throws IOException {
    return request.getReader().readLine();
  }

  @PostMapping("/part")
  public String part(HttpServletRequest request) throws IOException, ServletException {
    return request.getPart("file").getName();
  }

  @PostMapping("/parts")
  public int parts(HttpServletRequest request) throws IOException, ServletException {
    return request.getParts().size();
  }

  /** Classe de apoio dentro do controller. */
  static final class Helper {

    int read(HttpServletRequest request) throws IOException {
      return request.getInputStream().read();
    }
  }
}
