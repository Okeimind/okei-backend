package io.github.okeimind.shared.adapters.worm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * O diretório da WORM local: um valor só vale como está; numa lista, vale o primeiro cujo pai tem o
 * {@code ports.env}, sempre absoluto, para a aplicação na raiz e os testes no módulo usarem a mesma
 * WORM.
 */
class LocalWormDirectoryTest {

  @Test
  void singleValueIsUsedAsAnAbsolutePath(@TempDir Path root) {
    Path directory = root.resolve("worm");
    assertThat(LocalWormAutoConfiguration.directory(directory.toString())).isEqualTo(directory);
    assertThat(LocalWormAutoConfiguration.directory("relative/worm"))
        .isAbsolute()
        .isEqualTo(Path.of("relative/worm").toAbsolutePath().normalize());
  }

  @Test
  void listPicksTheDirectoryWhoseLocalFolderHasThePortsFile(@TempDir Path root) throws IOException {
    Path module = Files.createDirectories(root.resolve("okei-platform/.okei-local"));
    Path local = Files.createDirectories(root.resolve(".okei-local"));
    Files.writeString(local.resolve("ports.env"), "COMPOSE_PROJECT_NAME=x\n");
    String property = module.resolve("worm") + "," + local.resolve("worm");

    assertThat(LocalWormAutoConfiguration.directory(property)).isEqualTo(local.resolve("worm"));

    Files.writeString(module.resolve("ports.env"), "COMPOSE_PROJECT_NAME=y\n");
    assertThat(LocalWormAutoConfiguration.directory(property)).isEqualTo(module.resolve("worm"));
  }

  @Test
  void listWithoutThePortsFileFallsBackToTheFirst(@TempDir Path root) {
    String property = root.resolve("a/worm") + ", " + root.resolve("b/worm");
    assertThat(LocalWormAutoConfiguration.directory(property)).isEqualTo(root.resolve("a/worm"));
    assertThatThrownBy(() -> LocalWormAutoConfiguration.directory(" , "))
        .isInstanceOf(IllegalStateException.class);
  }
}
