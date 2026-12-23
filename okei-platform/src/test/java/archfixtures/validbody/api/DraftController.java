package archfixtures.validbody.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.Map;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Controller com corpos que cumprem e que não cumprem a regra do {@code @Valid}. */
@RestController
@RequestMapping("/v1/drafts")
public class DraftController {

  public record Draft(String name) {}

  @PostMapping
  public String create(@Valid @RequestBody Draft draft) {
    return draft.name();
  }

  @PutMapping("/{id}")
  public String replace(@Validated @RequestBody Draft draft) {
    return draft.name();
  }

  /** Isca: corpo sem {@code @Valid}. */
  @PatchMapping("/{id}")
  public String rename(@RequestBody Draft draft) {
    return draft.name();
  }

  /** Isca: restrição no parâmetro sem {@code @Valid} não valida o corpo por dentro. */
  @PostMapping("/import")
  public String importDraft(@NotNull @RequestBody Draft draft) {
    return draft.name();
  }

  /** Isca: o segundo parâmetro é o corpo, sem {@code @Valid}. */
  @PostMapping("/batch")
  public int batch(@RequestParam("mode") String mode, @RequestBody Map<String, Draft> drafts) {
    return drafts.size();
  }

  /** Sem corpo: fora da regra. */
  @PostMapping("/{id}/archive")
  public String archive(@RequestParam("reason") String reason) {
    return reason;
  }
}
