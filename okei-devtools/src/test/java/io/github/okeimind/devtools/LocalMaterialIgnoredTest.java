package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** O diretório do material local fica fora do git. */
class LocalMaterialIgnoredTest {

  @Test
  void gitIgnoresTheLocalMaterialDirectory() throws Exception {
    Path root = PrivateKeyFiles.repositoryRoot();

    assertThat(Files.readAllLines(root.resolve(".gitignore"))).contains(".okei-local/");
    if (Files.exists(root.resolve(".git"))) {
      for (String path : new String[] {".okei-local/", ".okei-local/pki/seal.p12"}) {
        Process process =
            new ProcessBuilder("git", "-C", root.toString(), "check-ignore", "-q", path)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as("git check-ignore %s", path).isZero();
      }
    }
  }
}
