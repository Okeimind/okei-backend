package io.github.okeimind.api.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A seção de validação do {@code docs/dev/api.md} descreve o 422 como ele sai: os cinco motivos, o
 * nome pelo Jackson e a ordem do esquema. O motivo já foi o nome da restrição em snake_case, e o
 * guia não volta a dizer isso.
 */
class ValidationGuideTest {

  private static String section;

  @BeforeAll
  static void readGuide() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    String guide =
        Files.readString(root.resolve("docs/dev/api.md"), StandardCharsets.UTF_8)
            .replaceAll("[ \\t]+", " ");
    int start = guide.indexOf("\n## Validação de corpo\n");
    assertThat(start).isPositive();
    section = guide.substring(start, guide.indexOf("\n## ", start + 1));
  }

  @Test
  void guideDescribesTheReasonsTheNameAndTheOrder() {
    assertThat(section)
        .contains("| `required` |")
        .contains("| `too_short` |")
        .contains("| `too_long` |")
        .contains("| `out_of_range` |")
        .contains("| `invalid_format` |")
        .contains("`@JsonProperty`")
        .contains("ordem do esquema")
        .contains("qualquer restrição fora da tabela | `invalid_format` |");
  }

  @Test
  void guideDoesNotDeriveTheReasonFromTheConstraintName() {
    assertThat(section).doesNotContain("snake_case", "not_blank", "`size`");
  }
}
