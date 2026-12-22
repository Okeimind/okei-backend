package io.github.okeimind.api.json;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.contract.OpenApiContract;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.databind.JsonNode;

/**
 * O teto de aninhamento que os documentos citam é o de {@link StrictJson#MAX_NESTING_DEPTH}: o
 * README, o {@code docs/dev/api.md} e o contrato, no bloco de limites do {@code info} e na resposta
 * {@code BadRequest}. Quem mudar a constante muda os documentos junto.
 */
class NestingCeilingDocsTest {

  private static final int CEILING = StrictJson.MAX_NESTING_DEPTH;

  private static String readme;
  private static String api;
  private static JsonNode contract;

  @BeforeAll
  static void readDocuments() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    readme = flat(Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8));
    api = flat(Files.readString(root.resolve("docs/dev/api.md"), StandardCharsets.UTF_8));
    contract = OpenApiContract.load().root();
  }

  @Test
  void readmeCitesTheCeiling() {
    assertThat(readme)
        .contains("Corpo com mais de " + CEILING + " níveis de objeto e lista aninhados sai 400")
        .contains("O corpo no teto de " + CEILING + " níveis de aninhamento")
        .contains("(" + CEILING + " níveis lidos, " + (CEILING + 1) + " com 400)");
  }

  @Test
  void readmeCitesTheDefaultOfJackson() {
    assertThat(readme)
        .contains(
            "abaixo do padrão de "
                + StreamReadConstraints.DEFAULT_MAX_DEPTH
                + " níveis do Jackson 3");
  }

  @Test
  void apiGuideCitesTheCeiling() {
    assertThat(api)
        .contains(
            "| Mais de " + CEILING + " níveis de objeto e lista aninhados | 400 `bad_request`");
  }

  @Test
  void contractLimitsBlockCitesTheCeiling() {
    assertThat(flat(contract.path("info").path("description").asString("")))
        .contains("- Corpo: até 256 KiB em toda operação.")
        .contains(
            "- Aninhamento: até "
                + CEILING
                + " níveis de objeto e lista no corpo JSON. Acima disso, 400 `bad_request`.");
  }

  @Test
  void badRequestResponseCitesTheCeiling() {
    String description =
        contract
            .path("components")
            .path("responses")
            .path("BadRequest")
            .path("description")
            .asString("");

    assertThat(flat(description))
        .contains("mais de " + CEILING + " níveis de objeto e lista aninhados: `bad_request`");
  }

  /** O texto com as quebras de linha e os espaços repetidos trocados por um espaço. */
  private static String flat(String text) {
    return text.replaceAll("\\s+", " ");
  }
}
