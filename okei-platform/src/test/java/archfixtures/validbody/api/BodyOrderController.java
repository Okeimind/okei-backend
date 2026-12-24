package archfixtures.validbody.api;

import archfixtures.validbody.api.DraftController.Draft;
import io.github.okeimind.api.BinaryBody;
import io.github.okeimind.api.paging.PageRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Iscas: parâmetro da requisição declarado depois do corpo. O primeiro método é o controle. */
@RestController
@RequestMapping("/v1/ordered/{id}")
public class BodyOrderController {

  @PostMapping("/body-last")
  public String bodyLast(
      @PathVariable("id") String id,
      @RequestHeader("X-Mode") String mode,
      @RequestParam("tag") String tag,
      PageRequest page,
      @Valid @RequestBody Draft draft,
      HttpServletRequest request,
      HttpServletResponse response) {
    return "";
  }

  @PostMapping("/query")
  public String queryAfter(@Valid @RequestBody Draft draft, @RequestParam("tag") String tag) {
    return "";
  }

  @PostMapping("/path")
  public String pathAfter(
      @Valid @RequestBody Draft draft, HttpServletRequest request, @PathVariable("id") String id) {
    return "";
  }

  @PostMapping("/header")
  public String headerAfter(@Valid @RequestBody Draft draft, @RequestHeader("X-Mode") String mode) {
    return "";
  }

  /** O {@code PageRequest} lê a query string e recusa o pedido inválido. */
  @PostMapping("/page")
  public String pageAfter(@Valid @RequestBody Draft draft, PageRequest page) {
    return "";
  }

  /** Rota da lista de teste: o {@code BinaryBody} é aceito, e o parâmetro depois dele, não. */
  @PutMapping("/binary")
  public String afterBinary(BinaryBody body, @RequestParam("tag") String tag) {
    return "";
  }
}
