package io.github.okeimind.sealing.signer.adapters.log;

import io.github.okeimind.sealing.signer.LocalOnly;
import io.github.okeimind.sealing.signer.SignatureLogException;
import io.github.okeimind.sealing.signer.SignatureLogPort;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * Registro do modo local, num diretório. A gravação passa por um arquivo temporário em {@code
 * .incoming} e cria a chave com um link físico, que falha se ela existe: a segunda escrita é
 * recusada e uma queda no meio não deixa objeto parcial. Não prova que só o assinante escreve nem
 * que o objeto não muda depois; isso é do provedor.
 */
public final class LocalSignatureLogAdapter implements SignatureLogPort, LocalOnly {

  public static final String DIRECTORY_PROPERTY = "okei.signer.log.local.directory";

  private static final String INCOMING = ".incoming";
  private static final Pattern KEY =
      Pattern.compile("signer/(?:production|sandbox)/[0-9]{4}-[0-9]{2}-[0-9]{2}/[0-9a-f-]{36}");

  private final Path root;

  public LocalSignatureLogAdapter(Path root) {
    this.root = root.toAbsolutePath().normalize();
  }

  @Override
  public void putNew(String key, byte[] content) {
    if (!KEY.matcher(key).matches()) {
      throw new SignatureLogException();
    }
    Path target = root.resolve(key);
    try {
      Files.createDirectories(target.getParent());
      Path temporary =
          Files.createTempFile(Files.createDirectories(root.resolve(INCOMING)), "object", ".tmp");
      try {
        Files.write(temporary, content);
        Files.createLink(target, temporary);
      } finally {
        Files.deleteIfExists(temporary);
      }
    } catch (IOException e) {
      throw new SignatureLogException();
    }
  }
}
