package io.github.okeimind.sealing.signer.adapters.kms;

import io.github.okeimind.sealing.signer.DataKeyWrapper;
import io.github.okeimind.sealing.signer.LocalOnly;
import io.github.okeimind.sealing.signer.PfxKeyException;
import io.github.okeimind.sealing.signer.PfxKeyPort;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * KMS do modo local: AES-256-GCM com uma chave mestra de desenvolvimento em {@code
 * .okei-local/signer-kms/master.key}, que não é a do keystore. Também embrulha, para a montagem do
 * pacote de teste.
 *
 * <p>O arquivo é recusado fora desse caminho, quando falta, é link simbólico, não tem 32 bytes ou
 * dá permissão a grupo ou a outros. Nenhum erro mostra bytes nem o caminho.
 */
public final class LocalPfxKeyAdapter implements PfxKeyPort, DataKeyWrapper, LocalOnly {

  public static final String MASTER_KEY_PROPERTY = "okei.signer.kms.local.master-key-file";

  private static final int KEY_LENGTH = 32;
  private static final int NONCE_LENGTH = 12;
  private static final int TAG_LENGTH = 16;
  private static final Set<PosixFilePermission> OWNER_ONLY =
      PosixFilePermissions.fromString("rwx------");
  private static final SecureRandom RANDOM = new SecureRandom();

  private final SecretKey masterKey;

  private LocalPfxKeyAdapter(SecretKey masterKey) {
    this.masterKey = masterKey;
  }

  /**
   * Lê a chave mestra.
   *
   * @throws IllegalStateException com a propriedade e o motivo
   */
  public static LocalPfxKeyAdapter fromFile(Path file) {
    Path path = file.toAbsolutePath().normalize();
    if (!path.endsWith(Path.of(".okei-local", "signer-kms", "master.key"))) {
      throw refusal("the master key must be at .okei-local/signer-kms/master.key");
    }
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
      throw refusal("the master key file is missing or is not a regular file");
    }
    byte[] raw = new byte[0];
    try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
      if (!ownerOnly(path) || !ownerOnly(path.getParent())) {
        throw refusal("the master key file or its directory allows access beyond the owner");
      }
      raw = in.readNBytes(KEY_LENGTH + 1);
      if (raw.length != KEY_LENGTH) {
        throw refusal("the master key file must have exactly 32 bytes");
      }
      return new LocalPfxKeyAdapter(new SecretKeySpec(raw, "AES"));
    } catch (IOException e) {
      throw refusal("the master key file could not be read");
    } finally {
      Arrays.fill(raw, (byte) 0);
    }
  }

  private static boolean ownerOnly(Path path) throws IOException {
    PosixFileAttributeView view =
        Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    return view == null || OWNER_ONLY.containsAll(view.readAttributes().permissions());
  }

  private static IllegalStateException refusal(String reason) {
    return new IllegalStateException(MASTER_KEY_PROPERTY + ": " + reason);
  }

  @Override
  public byte[] wrapDataKey(byte[] dataKey, byte[] context) {
    byte[] nonce = new byte[NONCE_LENGTH];
    RANDOM.nextBytes(nonce);
    try {
      byte[] sealed = cipher(Cipher.ENCRYPT_MODE, nonce, context).doFinal(dataKey);
      return ByteBuffer.allocate(nonce.length + sealed.length).put(nonce).put(sealed).array();
    } catch (GeneralSecurityException e) {
      throw new PfxKeyException();
    }
  }

  @Override
  public byte[] unwrapDataKey(byte[] wrappedDataKey, byte[] context) {
    if (wrappedDataKey.length <= NONCE_LENGTH + TAG_LENGTH) {
      throw new PfxKeyException();
    }
    byte[] nonce = Arrays.copyOf(wrappedDataKey, NONCE_LENGTH);
    try {
      return cipher(Cipher.DECRYPT_MODE, nonce, context)
          .doFinal(wrappedDataKey, NONCE_LENGTH, wrappedDataKey.length - NONCE_LENGTH);
    } catch (GeneralSecurityException e) {
      throw new PfxKeyException();
    }
  }

  private Cipher cipher(int mode, byte[] nonce, byte[] context) throws GeneralSecurityException {
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(mode, masterKey, new GCMParameterSpec(TAG_LENGTH * 8, nonce));
    cipher.updateAAD(context);
    return cipher;
  }

  @Override
  public String toString() {
    return "LocalPfxKeyAdapter[redacted]";
  }
}
