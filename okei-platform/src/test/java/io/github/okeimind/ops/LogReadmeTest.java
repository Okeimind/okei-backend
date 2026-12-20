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
        .contains("O arroba de largura total (U+FF20) não é reconhecido")
        .contains("e-mail escrito com ele sai sem máscara")
        .contains("Os dígitos de largura total (U+FF10 a U+FF19) estão no `\\p{Nd}`")
        .contains("também quando o número inteiro vem em largura total")
        .contains("A barra de largura total (U+FF0F) não conta como a barra do DDD")
        .contains("como os sobrescritos e os circulados");
  }

  @Test
  void readmeListsTheLineBreaksFullWidthPunctuationAndTheEmailCharacters() throws IOException {
    String section = logSection();

    assertThat(section)
        .contains("quebra de linha (LF, CR, U+000B, U+000C, U+0085, U+2028 e U+2029)")
        .contains("ponto U+FF0E, parênteses U+FF08 e U+FF09, sublinhado U+FF3F)")
        .contains("separadores árabes U+066B e U+066C")
        .contains("U+00B7, U+2024, U+2027, U+30FB e U+FF65")
        .contains("com caractere invisível (`\\p{Cf}`")
        .contains("arroba pequeno U+FE6B")
        .contains("ideográfico (U+3002 e U+FF61)");
  }

  @Test
  void readmeListsTheUnicodeHyphensInvisiblesAndDigitSystems() throws IOException {
    String section = logSection();

    assertThat(section)
        .contains("qualquer hífen do Unicode (`\\p{Pd}`")
        .contains("U+2010 a U+2015")
        .contains("sinal de menos U+2212")
        .contains("`\\p{Cf}`")
        .contains("U+00AD")
        .contains("U+200B")
        .contains("U+200C, U+200D, U+2060 e U+FEFF")
        .contains("`\\p{Mn}` e `\\p{Me}`")
        .contains("qualquer sistema numérico (`\\p{Nd}`)")
        .contains("árabes-índicos (U+0660 a U+0669)")
        .contains("árabes-índicos estendidos (U+06F0 a U+06F9)")
        .contains("o texto fora do número fica como está");
  }

  private static String logSection() throws IOException {
    String readme = Files.readString(README, StandardCharsets.UTF_8);
    int start = readme.indexOf("## Log de aplicação");
    assertThat(start).as("README section").isNotNegative();
    int end = readme.indexOf("\n## ", start + 1);
    return end < 0 ? readme.substring(start) : readme.substring(start, end);
  }
}
