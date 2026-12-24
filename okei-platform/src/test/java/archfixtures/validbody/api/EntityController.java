package archfixtures.validbody.api;

import archfixtures.validbody.api.DraftController.Draft;
import jakarta.validation.Valid;
import jakarta.validation.groups.Default;
import org.springframework.http.HttpEntity;
import org.springframework.http.RequestEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;

/** Corpos lidos por outros caminhos que não o {@code @Valid @RequestBody}. */
@RestController
@RequestMapping("/v1/entities")
public class EntityController {

  /** Grupo de validação que não estende o {@code Default}. */
  public interface Strict {}

  /** Grupo que estende o {@code Default}: roda as restrições do grupo padrão. */
  public interface Extended extends Default {}

  /** Isca: corpo por {@code HttpEntity}, que o Spring MVC não valida. */
  @PostMapping("/entity")
  public String entity(HttpEntity<Draft> body) {
    return "";
  }

  /** Isca: corpo por {@code RequestEntity}. */
  @PostMapping("/request-entity")
  public String requestEntity(RequestEntity<Draft> body) {
    return "";
  }

  /** Isca: grupo que deixa as restrições do grupo padrão de fora. */
  @PostMapping("/grouped")
  public String grouped(@Validated(Strict.class) @RequestBody Draft draft) {
    return "";
  }

  @PostMapping("/grouped-with-default")
  public String groupedWithDefault(@Validated({Default.class, Strict.class}) @RequestBody Draft d) {
    return "";
  }

  @PostMapping("/extended")
  public String extended(@Validated(Extended.class) @RequestBody Draft draft) {
    return "";
  }

  @PostMapping("/composed")
  public String composed(@ValidBody @RequestBody Draft draft) {
    return "";
  }

  /** Isca: parte de multipart sem {@code @Valid}. */
  @PostMapping("/part")
  public String part(@RequestPart("meta") Draft draft) {
    return "";
  }

  /** Isca: o multipart é recusado sob a {@code /v1} também com {@code @Valid}. */
  @PostMapping("/valid-part")
  public String validPart(@Valid @RequestPart("meta") Draft draft) {
    return "";
  }

  /** Isca: formulário ligado a objeto sem {@code @Valid}. */
  @PostMapping("/model")
  public String model(@ModelAttribute Draft draft) {
    return "";
  }

  @PostMapping("/valid-model")
  public String validModel(@Valid @ModelAttribute Draft draft) {
    return "";
  }

  /** Não é método de rota: o {@code HttpEntity} aqui não é corpo de requisição. */
  public String describe(HttpEntity<String> entity) {
    return "";
  }
}
