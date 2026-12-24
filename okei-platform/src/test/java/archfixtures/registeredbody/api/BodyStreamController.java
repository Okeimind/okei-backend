package archfixtures.registeredbody.api;

import java.io.InputStream;
import java.io.Reader;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Iscas de rota registrada: corpo cru e objeto ligado pelos parâmetros da requisição. */
@RestController
@RequestMapping("/v1/test/qa-body")
public class BodyStreamController {

  public record Filter(String name) {}

  @PostMapping("/input-stream")
  public String inputStream(InputStream body) {
    return "";
  }

  @PostMapping("/reader")
  public String reader(Reader body) {
    return "";
  }

  @PostMapping("/implicit")
  public String implicit(Filter filter) {
    return "";
  }
}
