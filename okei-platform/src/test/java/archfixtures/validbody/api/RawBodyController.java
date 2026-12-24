package archfixtures.validbody.api;

import archfixtures.validbody.api.DraftController.Draft;
import io.github.okeimind.api.BinaryBody;
import io.github.okeimind.api.paging.PageRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.InputStream;
import java.io.Reader;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Corpos fora do DTO lido pelo leitor estrito. As iscas com {@code @RequestBody} levam
 * {@code @Valid}, para serem recusadas só pelo tipo.
 */
@RestController
@RequestMapping("/v1/raw")
public class RawBodyController {

  @PostMapping("/stream")
  public String stream(InputStream body) {
    return "";
  }

  @PostMapping("/reader")
  public String reader(Reader body) {
    return "";
  }

  @PostMapping("/text")
  public String text(@Valid @RequestBody String body) {
    return "";
  }

  @PostMapping("/bytes")
  public String bytes(@Valid @RequestBody byte[] body) {
    return "";
  }

  @PostMapping("/map")
  public String map(@Valid @RequestBody Map<String, Draft> body) {
    return "";
  }

  @PostMapping("/tree")
  public String tree(@Valid @RequestBody JsonNode body) {
    return "";
  }

  @PostMapping("/any")
  public String any(@Valid @RequestBody Object body) {
    return "";
  }

  /** Isca: valor de uma lista fechada, que não é objeto. */
  public enum Mood {
    CALM
  }

  /** Isca: tipo que o leitor não instancia sozinho. */
  public abstract static class Shape {}

  @PostMapping("/enum")
  public String enumValue(@Valid @RequestBody Mood body) {
    return "";
  }

  @PostMapping("/abstract")
  public String abstractType(@Valid @RequestBody Shape body) {
    return "";
  }

  /** Isca: sem anotação, o Spring liga o objeto pelos parâmetros da requisição. */
  @GetMapping("/implicit")
  public String implicit(Draft filter) {
    return "";
  }

  /** Isca: corpo binário em rota que não está na lista. */
  @PostMapping("/{id}/content")
  public String upload(@PathVariable("id") String id, BinaryBody body) {
    return "";
  }

  /** A única rota da lista de teste. */
  @PutMapping("/{id}/content")
  public String listedUpload(@PathVariable("id") String id, BinaryBody body) {
    return "";
  }

  @GetMapping("/page")
  public String page(PageRequest page) {
    return "";
  }

  @GetMapping("/servlet")
  public String servlet(HttpServletRequest request, HttpServletResponse response) {
    response.setHeader("X-Method", request.getMethod());
    return request.getHeader("Accept");
  }
}
