package io.github.okeimind.shared.pdf.gate;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Objects;

/**
 * PDF em arquivo temporário. O nome é apagado assim que o arquivo é aberto: só este processo o
 * alcança, e o sistema libera o espaço no fechamento ou na queda do processo.
 */
final class TempFilePdfSource implements OwnedPdfSource {

  private final FileChannel file;
  private final long size;

  TempFilePdfSource(FileChannel file) throws IOException {
    this.file = file;
    this.size = file.size();
  }

  /** Cria o arquivo num diretório próprio dentro de {@code parent}, os dois só do dono. */
  static Path create(Path parent) throws IOException {
    Path directory =
        Files.createTempDirectory(
            parent,
            "okei-pdf",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    return Files.createTempFile(
        directory,
        "content",
        null,
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
  }

  /** Abre o arquivo de {@link #create} e apaga o nome dele e o diretório. */
  static FileChannel openAndUnlink(Path path) throws IOException {
    FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE);
    boolean unlinked = false;
    try {
      Files.delete(path);
      Files.delete(path.toAbsolutePath().getParent());
      unlinked = true;
      return channel;
    } finally {
      if (!unlinked) {
        channel.close();
      }
    }
  }

  @Override
  public long size() {
    return size;
  }

  @Override
  public void read(long position, ByteBuffer target) throws IOException {
    Objects.checkFromIndexSize(position, target.remaining(), size);
    long next = position;
    while (target.hasRemaining()) {
      int read = file.read(target, next);
      if (read < 0) {
        throw new EOFException("PDF content is shorter than its size");
      }
      next += read;
    }
  }

  @Override
  public void close() throws IOException {
    file.close();
  }
}
