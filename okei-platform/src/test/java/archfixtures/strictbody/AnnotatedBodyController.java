package archfixtures.strictbody;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonIgnoreType;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Corpos com as anotações que tiram da leitura estrita o nome do campo, uma por operação. */
@RestController
@RequestMapping("/v1/bodies")
public class AnnotatedBodyController {

  /** Isca: corpo polimórfico pelo {@code @JsonTypeInfo}, dentro de uma lista. */
  public record Drawing(List<Shape> shapes) {}

  @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
  public interface Shape {}

  /** Isca: os subtipos declarados numa interface acima do tipo do campo, num valor de mapa. */
  public record Gallery(Map<String, Circle[]> rounds) {}

  @JsonSubTypes(@JsonSubTypes.Type(Circle.class))
  public interface Figure {}

  public record Circle(int radius) implements Figure {}

  /** Isca: campos do objeto de dentro no objeto de fora. */
  public record Person(String name, @JsonUnwrapped Address address) {}

  public record Address(String street) {}

  /** Isca: tipo ignorado pelo Jackson. */
  public record Batch(Origin origin) {}

  @JsonIgnoreType
  public record Origin(String host) {}

  /** Isca: campos ignorados na classe do corpo. */
  @JsonIgnoreProperties("internal")
  public record Report(String title, String internal) {}

  /** Isca: a anotação na superclasse, com o tipo do campo vindo só do criador e do setter. */
  public static class Order extends Base {
    private String text = "";

    public Order(Item first) {
      this.text = first.toString();
    }

    public void setSecond(Extra second) {
      this.text = second.toString();
    }

    public String getText() {
      return text;
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class Base {}

  @JsonIgnoreType
  public record Item(String name) {}

  @JsonIgnoreType
  public record Extra(String name) {}

  /** Controle: nome próprio no JSON, campo ignorado, lista, mapa, enum e um tipo que se contém. */
  public record Clean(
      @JsonProperty("given_name") String name,
      @JsonIgnore String derived,
      List<Address> addresses,
      Map<String, Clean> children,
      Level level) {}

  public enum Level {
    LOW,
    HIGH
  }

  @PostMapping("/drawing")
  public String drawing(@Valid @RequestBody Drawing body) {
    return "";
  }

  @PostMapping("/gallery")
  public String gallery(@Valid @RequestBody Gallery body) {
    return "";
  }

  @PostMapping("/person")
  public String person(@Valid @RequestBody Person body) {
    return "";
  }

  @PostMapping("/batch")
  public String batch(@Valid @RequestBody Batch body) {
    return "";
  }

  @PostMapping("/report")
  public String report(@Valid @RequestBody Report body) {
    return "";
  }

  @PostMapping("/order")
  public String order(@Valid @RequestBody Order body) {
    return "";
  }

  @PostMapping("/clean")
  public String clean(@Valid @RequestBody Clean body) {
    return "";
  }

  /** Controle: o tipo da resposta não é lido do corpo. */
  @PostMapping("/answer")
  public Report answer(@Valid @RequestBody Address body) {
    return new Report("", "");
  }
}
