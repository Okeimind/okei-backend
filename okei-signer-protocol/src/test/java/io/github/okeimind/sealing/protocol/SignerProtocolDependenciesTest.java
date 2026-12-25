package io.github.okeimind.sealing.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * O módulo não tem dependência fora do escopo {@code test}. A lista vem do Maven, com as
 * transitivas, gravada em {@code target/dependency-list.txt}.
 */
class SignerProtocolDependenciesTest {

  /** {@code grupo:artefato:tipo:versão:escopo}, com classificador e nome de módulo opcionais. */
  private static final Pattern DEPENDENCY =
      Pattern.compile("^\\s+([^:\\s]+:[^:\\s]+)(?::[^:\\s]+)+:([a-z]+)(?:\\s.*)?$");

  @Test
  void moduleHasOnlyTestDependencies() throws IOException {
    String file = System.getProperty("okei.dependency-list-file");
    assertThat(file).as("rode pelo Maven: okei.dependency-list-file").isNotNull();
    List<String> scopes =
        Files.readAllLines(Path.of(file)).stream()
            .map(DEPENDENCY::matcher)
            .filter(java.util.regex.Matcher::matches)
            .map(match -> match.group(1) + " " + match.group(2))
            .toList();

    // Sem o JUnit na lista, o arquivo está vazio ou o formato mudou, e o teste não provaria nada.
    assertThat(scopes).contains("org.junit.jupiter:junit-jupiter test");
    assertThat(scopes).allMatch(line -> line.endsWith(" test"));
  }
}
