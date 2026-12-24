package archfixtures.unseenbody.api;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Isca: um método sem rota, que o Spring chama antes da rota, recebe o corpo cru. */
@RestController
@PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
@RequestMapping("/v1/test/unseen/preloaded-stream")
public class PreloadedStreamController {

  @ModelAttribute
  void load(InputStream body, HttpServletRequest request) throws IOException {
    request.setAttribute("raw", body.readAllBytes());
  }

  @PostMapping
  public String raw(@RequestAttribute("raw") byte[] raw) {
    return "length=" + raw.length;
  }
}
