package archfixtures.fieldreasons.api;

import jakarta.validation.Valid;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Iscas: a restrição própria num objeto aninhado, na classe de um corpo com {@code @Validated} e
 * num parâmetro de consulta.
 */
@RestController
public class OwnRuleController {

  public record Person(@Valid Contact contact) {}

  public record Contact(@OwnRule String phone) {}

  @OwnRule
  public record Pair(String left, String right) {}

  @PostMapping("/v1/people")
  public String create(@Valid @RequestBody Person person) {
    return "";
  }

  @PostMapping("/v1/pairs")
  public String pair(@Validated @RequestBody Pair pair) {
    return "";
  }

  @GetMapping("/v1/people")
  public String list(@RequestParam("phone") @OwnRule String phone) {
    return "";
  }
}
