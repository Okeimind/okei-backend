package io.github.okeimind.privacy;

import io.github.okeimind.privacy.adapters.kms.LocalKmsAdapter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;

/**
 * Chave mestra de teste do KMS local, gerada por código a cada chamada num diretório temporário, em
 * {@code <diretório>/.okei-local/kms/master.key}, com o diretório em 700 e o arquivo em 600. O
 * {@code .okei-local/} do repositório nunca é lido.
 */
public final class TestMasterKeys {

  private static final SecureRandom RANDOM = new SecureRandom();

  private TestMasterKeys() {}

  /** Arquivo da chave mestra e os bytes dela, para os testes que procuram a chave no log. */
  public record MasterKey(Path file, byte[] bytes) {
    public LocalKmsAdapter kms() {
      return LocalKmsAdapter.fromFile(file);
    }
  }

  public static MasterKey write(Path directory) {
    return write(directory, randomBytes(32));
  }

  public static MasterKey write(Path directory, byte[] bytes) {
    try {
      Path kms = Files.createDirectories(directory.resolve(".okei-local").resolve("kms"));
      Files.setPosixFilePermissions(kms, PosixFilePermissions.fromString("rwx------"));
      Path file = kms.resolve("master.key");
      Files.write(file, bytes);
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
      return new MasterKey(file, bytes.clone());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static byte[] randomBytes(int length) {
    byte[] bytes = new byte[length];
    RANDOM.nextBytes(bytes);
    return bytes;
  }
}
