package archfixtures.registeredbody.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Controle: corpo recebido por um DTO validado. */
@RestController
public class BodyDtoController {

  public record Draft(@NotBlank String name) {}

  @PostMapping("/v1/test/qa-body/dto")
  public String create(@Valid @RequestBody Draft draft) {
    return draft.name();
  }
}
