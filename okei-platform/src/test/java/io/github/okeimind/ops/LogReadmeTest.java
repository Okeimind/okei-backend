package io.github.okeimind.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** O README descreve os limites da troca de mensagens de exceção no log. */
class LogReadmeTest {

  private static final Path README =
      Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
          .toAbsolutePath()
          .getParent()
          .resolve("README.md");

  @Test
  void readmeDescribesTheExceptionWithItsOwnToString() throws IOException {
    String section = logSection();

    assertThat(section)
        .contains("`toString()` próprio")
        .contains("`LOG.error(\"falhou: \" + e, e)`")
        .contains("diferente de `getMessage()`")
        .contains("anexar a exceção ao evento")
        .contains("não concatenar nada dela ao texto");
  }

  @Test
  void readmeListsThePhoneSeparatorsAndTheFullWidthLimit() throws IOException {
    String section = logSection();

    assertThat(section)
        .contains("separador de espaço do Unicode (`\\p{Zs}`")
        .contains("U+202F")
        .contains("tabulação")
        .contains("`71/99999-1234` vira `**/*****-**34`")
        .contains("`12/12/2026`")
        .contains("Dígitos e arroba de largura total (U+FF10 a U+FF19 e U+FF20)")
        .contains("saem sem máscara");
  }

  private static String logSection() throws IOException {
    String readme = Files.readString(README, StandardCharsets.UTF_8);
    int start = readme.indexOf("## Log de aplicação");
    assertThat(start).as("README section").isNotNegative();
    int end = readme.indexOf("\n## ", start + 1);
    return end < 0 ? readme.substring(start) : readme.substring(start, end);
  }
}
