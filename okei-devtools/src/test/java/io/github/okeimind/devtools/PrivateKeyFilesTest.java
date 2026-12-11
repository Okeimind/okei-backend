package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Nenhuma chave privada versionada no repositório. */
class PrivateKeyFilesTest {

  @TempDir Path temp;

  /** PEM com uma chave privada gerada agora; nada disso fica no código-fonte. */
  private static String generatedPrivateKeyPem() throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    String body =
        Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
            .encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
    String label = PrivateKeyFiles.PRIVATE_KEY_MARKER;
    return "-----BEGIN " + label + "-----\n" + body + "\n-----END " + label + "-----\n";
  }

  private static String certificatePem() throws Exception {
    return "-----BEGIN CERTIFICATE-----\n"
        + Base64.getMimeEncoder().encodeToString(new byte[] {1, 2, 3})
        + "\n-----END CERTIFICATE-----\n";
  }

  private static void plant(Path root) throws Exception {
    Files.createDirectories(root.resolve("src/main/resources"));
    Files.writeString(root.resolve("src/main/resources/decoy.pem"), generatedPrivateKeyPem());
    Files.write(root.resolve("src/main/resources/decoy.p12"), new byte[] {0x30, 0x00});
    Files.write(root.resolve("decoy.PFX"), new byte[] {0x30, 0x00});
    Files.writeString(root.resolve("decoy.key"), generatedPrivateKeyPem());
    Files.writeString(root.resolve("src/main/resources/public.pem"), certificatePem());
    Files.writeString(root.resolve("README.md"), "nada aqui\n");
  }

  private static boolean git(Path dir, String... args) throws Exception {
    String[] command = new String[args.length + 3];
    command[0] = "git";
    command[1] = "-C";
    command[2] = dir.toString();
    System.arraycopy(args, 0, command, 3, args.length);
    try {
      Process process =
          new ProcessBuilder(command)
              .redirectErrorStream(true)
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .start();
      return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
    } catch (java.io.IOException e) {
      return false;
    }
  }

  @Test
  void repositoryHasNoVersionedPrivateKeyFile() throws Exception {
    Path root = PrivateKeyFiles.repositoryRoot();

    PrivateKeyFiles.Scan scan = PrivateKeyFiles.scan(root);

    assertThat(scan.privateKeyFiles())
        .as("arquivos com chave privada (fonte: %s)", scan.source())
        .isEmpty();
    if (Files.exists(root.resolve(".git"))) {
      assertThat(scan.source()).isEqualTo(PrivateKeyFiles.Source.GIT);
    }
  }

  @Test
  void detectsDecoysStagedInATemporaryGitRepository() throws Exception {
    assumeTrue(git(temp, "init", "-q"), "git indisponível");
    plant(temp);
    assumeTrue(git(temp, "add", "--force", "--all"));

    PrivateKeyFiles.Scan scan = PrivateKeyFiles.scan(temp);

    assertThat(scan.source()).isEqualTo(PrivateKeyFiles.Source.GIT);
    assertThat(scan.privateKeyFiles())
        .containsExactlyInAnyOrder(
            "src/main/resources/decoy.pem",
            "src/main/resources/decoy.p12",
            "decoy.PFX",
            "decoy.key");
  }

  @Test
  void ignoresUntrackedFilesWhenTheRepositoryIsAGitCheckout() throws Exception {
    assumeTrue(git(temp, "init", "-q"), "git indisponível");
    plant(temp);

    assertThat(PrivateKeyFiles.scan(temp).privateKeyFiles()).isEmpty();
  }

  @Test
  void fallsBackToTheFileTreeOutsideAGitCheckout() throws Exception {
    plant(temp);
    Files.createDirectories(temp.resolve("target"));
    Files.writeString(temp.resolve("target/build.pem"), generatedPrivateKeyPem());
    Files.createDirectories(temp.resolve(".okei-local/pki"));
    Files.write(temp.resolve(".okei-local/pki/seal.p12"), new byte[] {0x30, 0x00});

    PrivateKeyFiles.Scan scan = PrivateKeyFiles.scan(temp);

    assertThat(scan.source()).isEqualTo(PrivateKeyFiles.Source.FILE_TREE);
    assertThat(scan.privateKeyFiles())
        .containsExactlyInAnyOrder(
            Path.of("src/main/resources/decoy.pem").toString(),
            Path.of("src/main/resources/decoy.p12").toString(),
            "decoy.PFX",
            "decoy.key");
  }
}
