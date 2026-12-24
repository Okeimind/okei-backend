package archfixtures.validbody.api;

import com.fasterxml.jackson.annotation.JsonCreator;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Iscas: DTO cujo criador recebe o corpo inteiro, e não os campos dele. O último é o controle, com
 * o criador que lê por campo.
 */
@RestController
@RequestMapping("/v1/whole-body")
public class WholeBodyController {

  /** Recebe um texto como corpo. */
  public record Text(String text) {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public Text {}
  }

  /** Recebe qualquer JSON como corpo. */
  public record Tree(JsonNode tree) {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public Tree {}
  }

  /** Sem o modo: o argumento não tem o nome de um campo, e o Jackson o trata como delegante. */
  public static final class Inferred {

    private final int size;

    @JsonCreator
    public Inferred(String content) {
      this.size = content.length();
    }

    public int getSize() {
      return size;
    }
  }

  /** Um argumento só, lido pelo nome do campo. */
  public record Named(String text) {
    @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
    public Named {}
  }

  @PostMapping("/text")
  public String text(@Valid @RequestBody Text body) {
    return "";
  }

  @PostMapping("/tree")
  public String tree(@Valid @RequestBody Tree body) {
    return "";
  }

  @PostMapping("/inferred")
  public String inferred(@Valid @RequestBody Inferred body) {
    return "";
  }

  @PostMapping("/named")
  public String named(@Valid @RequestBody Named body) {
    return "";
  }
}
