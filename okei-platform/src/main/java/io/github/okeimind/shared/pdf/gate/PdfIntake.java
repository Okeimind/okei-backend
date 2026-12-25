package io.github.okeimind.shared.pdf.gate;

import io.github.okeimind.shared.pdf.PdfRefusal;
import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Recebe os bytes de um PDF antes de ele ser aberto. Quem recebe escreve em {@link #output} e
 * entrega o objeto à {@link PdfUse}, que passa a ser a dona do conteúdo, aceito ou recusado. Sem a
 * entrega, {@link #close} apaga o que foi escrito.
 */
public final class PdfIntake implements Closeable {

  private final long maxBytes;
  private final @Nullable FileChannel file;
  private final List<byte[]> blocks = new ArrayList<>();
  private final OutputStream output = new Output();
  private long written;
  private boolean finished;

  private PdfIntake(long maxBytes, @Nullable FileChannel file) {
    if (maxBytes < 1) {
      throw new IllegalArgumentException("maxBytes must be positive");
    }
    this.maxBytes = maxBytes;
    this.file = file;
  }

  /**
   * Para o PDF de terceiro e para o original lido do storage: arquivo temporário só do dono.
   *
   * @throws IOException se o arquivo não puder ser criado
   */
  public static PdfIntake toTempFile(long maxBytes) throws IOException {
    return toTempFile(maxBytes, Path.of(System.getProperty("java.io.tmpdir")));
  }

  static PdfIntake toTempFile(long maxBytes, Path parent) throws IOException {
    FileChannel file = TempFilePdfSource.openAndUnlink(TempFilePdfSource.create(parent));
    return new PdfIntake(maxBytes, file);
  }

  /**
   * Só para o envio que já chega na memória e para os bytes que a plataforma produz. O {@code
   * PdfGateRuleTest} tem a lista de quem pode chamar.
   */
  public static PdfIntake inMemory(long maxBytes) {
    return new PdfIntake(maxBytes, null);
  }

  /** Onde escrever o conteúdo. Passar do tamanho máximo sai como {@link PdfRefusedException}. */
  public OutputStream output() {
    return output;
  }

  /** Encerra a escrita. A partir daqui o conteúdo é de quem chamou. */
  OwnedPdfSource finish() throws IOException {
    requireWriting();
    finished = true;
    return file == null ? new InMemoryPdfSource(blocks, written) : new TempFilePdfSource(file);
  }

  private void requireWriting() {
    if (finished) {
      throw new IllegalStateException("The PDF content was already handed over or discarded");
    }
  }

  @Override
  public void close() throws IOException {
    if (!finished) {
      finished = true;
      blocks.clear();
      if (file != null) {
        file.close();
      }
    }
  }

  private final class Output extends OutputStream {

    @Override
    public void write(int value) throws IOException {
      write(new byte[] {(byte) value}, 0, 1);
    }

    @Override
    public void write(byte[] buffer, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, buffer.length);
      requireWriting();
      if (length > maxBytes - written) {
        throw new PdfRefusedException(PdfRefusal.LIMIT_EXCEEDED);
      }
      if (file == null) {
        keep(buffer, offset, length);
      } else {
        ByteBuffer content = ByteBuffer.wrap(buffer, offset, length);
        while (content.hasRemaining()) {
          file.write(content);
        }
      }
      written += length;
    }

    private void keep(byte[] buffer, int offset, int length) {
      int copied = 0;
      while (copied < length) {
        int start = (int) ((written + copied) % InMemoryPdfSource.BLOCK);
        if (start == 0) {
          blocks.add(new byte[InMemoryPdfSource.BLOCK]);
        }
        int part = Math.min(length - copied, InMemoryPdfSource.BLOCK - start);
        System.arraycopy(buffer, offset + copied, blocks.getLast(), start, part);
        copied += part;
      }
    }
  }
}
