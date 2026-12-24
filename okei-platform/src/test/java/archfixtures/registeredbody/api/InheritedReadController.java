package archfixtures.registeredbody.api;

import archfixtures.registeredbody.support.BodyReadingBase;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Isca: quem lê o corpo é um método herdado, declarado na superclasse. */
@RestController
public class InheritedReadController extends BodyReadingBase {

  @PostMapping("/v1/test/qa-body/inherited")
  public int inherited(HttpServletRequest request) throws IOException {
    return firstByte(request);
  }
}
