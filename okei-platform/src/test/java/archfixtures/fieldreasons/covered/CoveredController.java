package archfixtures.fieldreasons.covered;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Controle: todas as restrições estão na tabela, uma delas dentro de uma composta. */
@RestController
public class CoveredController {

  /** Composta sem validador próprio: quem recusa é o {@code Pattern} de dentro. */
  @Pattern(regexp = "[a-z]+")
  @Constraint(validatedBy = {})
  @Target(ElementType.FIELD)
  @Retention(RetentionPolicy.RUNTIME)
  public @interface LowerCase {

    String message() default "refused";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
  }

  public record Note(@NotBlank String label, @LowerCase String slug, @Valid List<Tag> tags) {}

  public record Tag(@Size(max = 8) String name) {}

  @PostMapping("/v1/notes")
  public String create(
      @Valid @RequestBody Note note, @RequestParam("tag") @Size(max = 8) String tag) {
    return "";
  }
}
