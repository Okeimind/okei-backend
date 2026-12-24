package archfixtures.unseenbody.api;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.support.StandardServletMultipartResolver;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.util.ContentCachingRequestWrapper;

/**
 * Iscas: o corpo entra sem parâmetro de corpo no método, por classe do Spring que o lê ou pelos
 * parâmetros de formulário que o servidor monta. O último método é o controle, sem corpo nenhum.
 */
@RestController
@PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
@RequestMapping("/v1/test/unseen")
public class UnseenBodyController {

  @PostMapping("/converter")
  public String converter(HttpServletRequest request) throws IOException {
    return new StringHttpMessageConverter()
        .read(String.class, new ServletServerHttpRequest(request));
  }

  @PostMapping("/server-request")
  public String serverRequest(HttpServletRequest request) throws Exception {
    return ServerRequest.create(request, List.of(new StringHttpMessageConverter()))
        .body(String.class);
  }

  @PostMapping("/caching")
  public String caching(HttpServletRequest request) {
    ContentCachingRequestWrapper copy = new ContentCachingRequestWrapper(request, 1_024);
    return copy.getParameterMap().keySet() + "=" + copy.getContentAsByteArray().length;
  }

  @PostMapping("/multipart")
  public String multipart(HttpServletRequest request) {
    return new StandardServletMultipartResolver().resolveMultipart(request).getFile("f").getName();
  }

  @PostMapping("/form-map")
  public String formMap(@RequestParam MultiValueMap<String, String> all) {
    return "form=" + all.keySet();
  }

  @PostMapping("/form-plain-map")
  public String formPlainMap(@RequestParam Map<String, String> all) {
    return "form=" + all.keySet();
  }

  @PostMapping("/form-one")
  public String formOne(@RequestParam("title") String title) {
    return title;
  }

  @PostMapping("/parameter")
  public String parameter(HttpServletRequest request) {
    return request.getParameter("title");
  }

  @PostMapping("/bodyless")
  public String bodyless() {
    return "ok";
  }
}
