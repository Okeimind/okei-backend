package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * O comando do gate do módulo roda os testes de integração por {@code -Dit.test='Dev*IT'}. Toda
 * classe {@code *IT} do módulo precisa casar com esse padrão, senão fica fora do comando.
 */
class IntegrationTestNamesTest {

  static final String GATE_PATTERN = "Dev[A-Za-z0-9]*IT";

  static List<String> integrationTestNames(Path testSources) throws IOException {
    try (Stream<Path> files = Files.walk(testSources)) {
      return files
          .map(file -> file.getFileName().toString())
          .filter(name -> name.endsWith("IT.java"))
          .map(name -> name.substring(0, name.length() - ".java".length()))
          .sorted()
          .toList();
    }
  }

  @Test
  void everyIntegrationTestMatchesTheGateCommand() throws IOException {
    Path testSources = PrivateKeyFiles.repositoryRoot().resolve("okei-devtools/src/test/java");

    assertThat(integrationTestNames(testSources))
        .contains("DevTsaIT", "DevCrlIT", "DevPkiScriptIT", "DevPkiJarIT")
        .allSatisfy(name -> assertThat(name).matches(GATE_PATTERN));
  }
}
