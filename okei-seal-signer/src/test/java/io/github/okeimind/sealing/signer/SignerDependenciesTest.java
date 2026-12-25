package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * O processo que tem a chave de selo carrega só o protocolo além do JDK. A lista vem do Maven, com
 * as transitivas e o escopo de cada uma, e tudo o que não é {@code test} precisa estar aqui.
 */
class SignerDependenciesTest {

  private static final List<String> ALLOWED =
      List.of("io.github.okeimind:okei-signer-protocol compile");

  /** {@code grupo:artefato:tipo:versão:escopo}, com classificador e nome de módulo opcionais. */
  private static final Pattern DEPENDENCY =
      Pattern.compile("^\\s+([^:\\s]+:[^:\\s]+)(?::[^:\\s]+)+:([a-z]+)(?:\\s.*)?$");

  @Test
  void onlyTheProtocolIsOutsideTheTestScope() throws IOException {
    String file = System.getProperty("okei.dependency-list-file");
    assertThat(file).as("rode pelo Maven: okei.dependency-list-file").isNotNull();
    List<String> dependencies =
        Files.readAllLines(Path.of(file)).stream()
            .map(DEPENDENCY::matcher)
            .filter(Matcher::matches)
            .map(match -> match.group(1) + " " + match.group(2))
            .toList();

    // Controle de que o formato foi lido: as de teste conhecidas estão na lista.
    assertThat(dependencies)
        .contains("org.junit.jupiter:junit-jupiter test", "io.github.okeimind:okei-devtools test");
    assertThat(dependencies.stream().filter(line -> !line.endsWith(" test")))
        .containsExactlyElementsOf(ALLOWED);
  }
}
