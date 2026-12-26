package io.github.okeimind.shared.pdf.gate;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.apache.pdfbox.io.RandomAccessRead;
import org.apache.pdfbox.io.RandomAccessReadView;
import org.jspecify.annotations.Nullable;

/**
 * Leitura do PDFBox sobre os primeiros {@code length} bytes de um {@link PdfSource}. Guarda poucos
 * blocos, porque o parser vai e volta entre a tabela, os objetos e os fluxos. Fechar não fecha a
 * fonte, que é do {@link CheckedPdf}.
 */
final class SourceReader implements RandomAccessRead {

  private static final int BLOCK = 1 << 14;
  private static final int BLOCKS = 16;

  private final PdfSource source;
  private final long length;
  private final Map<Long, byte[]> blocks = new LinkedHashMap<>(BLOCKS, 0.75f, true);
  private byte @Nullable [] current;
  private long currentIndex = -1;
  private long position;
  private boolean closed;

  SourceReader(PdfSource source, long length) {
    this.source = source;
    this.length = Objects.checkIndex(length, source.size() + 1);
  }

  @Override
  public int read() throws IOException {
    requireOpen();
    if (position >= length) {
      return -1;
    }
    byte value = block(position / BLOCK)[(int) (position % BLOCK)];
    position++;
    return value & 0xff;
  }

  @Override
  public int read(byte[] buffer, int offset, int count) throws IOException {
    requireOpen();
    Objects.checkFromIndexSize(offset, count, buffer.length);
    if (count == 0) {
      return 0;
    }
    if (position >= length) {
      return -1;
    }
    int start = (int) (position % BLOCK);
    int read = (int) Math.min(Math.min(count, BLOCK - start), length - position);
    System.arraycopy(block(position / BLOCK), start, buffer, offset, read);
    position += read;
    return read;
  }

  private byte[] block(long index) throws IOException {
    if (current != null && index == currentIndex) {
      return current;
    }
    byte[] block = blocks.get(index);
    if (block == null) {
      block = new byte[(int) Math.min(BLOCK, length - index * BLOCK)];
      source.read(index * BLOCK, ByteBuffer.wrap(block));
      if (blocks.size() == BLOCKS) {
        blocks.remove(blocks.keySet().iterator().next());
      }
      blocks.put(index, block);
    }
    current = block;
    currentIndex = index;
    return block;
  }

  private void requireOpen() throws IOException {
    if (closed) {
      throw new IOException("PDF content is closed");
    }
  }

  @Override
  public long getPosition() throws IOException {
    requireOpen();
    return position;
  }

  @Override
  public void seek(long target) throws IOException {
    requireOpen();
    if (target < 0) {
      throw new IOException("Negative position in the PDF content");
    }
    position = Math.min(target, length);
  }

  @Override
  public long length() throws IOException {
    requireOpen();
    return length;
  }

  @Override
  public boolean isEOF() throws IOException {
    requireOpen();
    return position >= length;
  }

  @Override
  public RandomAccessReadView createView(long start, long viewLength) throws IOException {
    requireOpen();
    return new RandomAccessReadView(this, start, viewLength);
  }

  @Override
  public boolean isClosed() {
    return closed;
  }

  @Override
  public void close() {
    closed = true;
    blocks.clear();
    current = null;
  }
}
