package io.github.okeimind.privacy.adapters.kms;

import io.github.okeimind.privacy.GeneratedDataKey;
import io.github.okeimind.privacy.KmsException;
import io.github.okeimind.privacy.KmsPort;
import io.github.okeimind.privacy.internal.keys.Aead;
import io.github.okeimind.shared.LocalAdapter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import javax.crypto.SecretKey;

/**
 * {@link KmsPort} do modo local: embrulha a KEK de dados com AES-256-GCM e a chave mestra de
 * desenvolvimento, gerada por {@code scripts/dev-credentials.sh} em {@code
 * .okei-local/kms/master.key}.
 *
 * <p>A chave mestra não sai do objeto: nenhum método a devolve e o {@link #toString()} e as
 * exceções não mostram bytes. O arquivo é recusado quando está fora de {@code
 * .okei-local/kms/master.key}, quando falta, quando é link simbólico, quando não tem 32 bytes e,
 * onde o sistema de arquivos é POSIX, quando o arquivo ou o diretório {@code kms} dão permissão a
 * grupo ou a outros.
 */
@LocalAdapter
public final class LocalKmsAdapter implements KmsPort {

  public static final String PROPERTY = "okei.kms.local.master-key-file";

  private static final Set<PosixFilePermission> BEYOND_THE_OWNER =
      EnumSet.of(
          PosixFilePermission.GROUP_READ,
          PosixFilePermission.GROUP_WRITE,
          PosixFilePermission.GROUP_EXECUTE,
          PosixFilePermission.OTHERS_READ,
          PosixFilePermission.OTHERS_WRITE,
          PosixFilePermission.OTHERS_EXECUTE);

  private static final SecureRandom RANDOM = new SecureRandom();

  private final SecretKey masterKey;

  private LocalKmsAdapter(SecretKey masterKey) {
    this.masterKey = masterKey;
  }

  /**
   * Lê a chave mestra do arquivo, depois de conferir o caminho, o tipo, as permissões e o tamanho.
   *
   * @throws IllegalStateException com o motivo, sem bytes da chave nem o caminho absoluto
   */
  public static LocalKmsAdapter fromFile(Path file) {
    Path path = file.toAbsolutePath().normalize();
    Path kms = path.getParent();
    if (!path.endsWith(Path.of(".okei-local", "kms", "master.key"))) {
      throw refusal("the master key must be at .okei-local/kms/master.key");
    }
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
      throw refusal("the master key file is missing or is not a regular file");
    }
    PosixFileAttributeView fileView =
        Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    PosixFileAttributeView directoryView =
        Files.getFileAttributeView(kms, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    try {
      if (directoryView != null && beyondTheOwner(directoryView)) {
        throw refusal("the .okei-local/kms directory allows access beyond the owner");
      }
      if (fileView != null && beyondTheOwner(fileView)) {
        throw refusal("the master key file allows access beyond the owner");
      }
      if (Files.size(path) != Aead.KEY_BYTES) {
        throw refusal("the master key file must have exactly 32 bytes");
      }
      byte[] raw = Files.readAllBytes(path);
      try {
        if (raw.length != Aead.KEY_BYTES) {
          throw refusal("the master key file must have exactly 32 bytes");
        }
        return new LocalKmsAdapter(Aead.key(raw));
      } finally {
        Arrays.fill(raw, (byte) 0);
      }
    } catch (IOException e) {
      throw refusal("the master key file could not be read");
    }
  }

  private static boolean beyondTheOwner(PosixFileAttributeView view) throws IOException {
    Set<PosixFilePermission> permissions = view.readAttributes().permissions();
    return permissions.stream().anyMatch(BEYOND_THE_OWNER::contains);
  }

  private static IllegalStateException refusal(String reason) {
    return new IllegalStateException(PROPERTY + ": " + reason);
  }

  @Override
  public GeneratedDataKey generateDataKey(byte[] context) {
    byte[] plaintext = new byte[Aead.KEY_BYTES];
    RANDOM.nextBytes(plaintext);
    try {
      return new GeneratedDataKey(plaintext, Aead.encrypt(masterKey, plaintext, context));
    } finally {
      Arrays.fill(plaintext, (byte) 0);
    }
  }

  @Override
  public byte[] unwrapDataKey(byte[] wrappedDataKey, byte[] context) {
    try {
      return Aead.decrypt(masterKey, wrappedDataKey, context);
    } catch (Aead.AeadFailureException e) {
      throw new KmsException("data key unwrap failed");
    }
  }

  @Override
  public String toString() {
    return "LocalKmsAdapter[redacted]";
  }
}
