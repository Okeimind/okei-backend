package archfixtures.unseenbody.api;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.RequestEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Isca: o mesmo, com o corpo por {@code RequestEntity}. */
@RestController
@PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
@RequestMapping("/v1/test/unseen/preloaded-entity")
public class PreloadedEntityController {

  @ModelAttribute
  void load(RequestEntity<String> body, HttpServletRequest request) {
    request.setAttribute("raw", body.getBody());
  }

  @PostMapping
  public String raw(@RequestAttribute("raw") String raw) {
    return "length=" + raw.length();
  }
}
