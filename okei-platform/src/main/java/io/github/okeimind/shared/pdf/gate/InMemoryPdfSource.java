package io.github.okeimind.shared.pdf.gate;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;

/** PDF em blocos na memória, para o conteúdo que já chega nela ou que a plataforma produz. */
final class InMemoryPdfSource implements OwnedPdfSource {

  static final int BLOCK = 1 << 16;

  private List<byte[]> blocks;
  private final long size;

  /** Todo bloco tem {@link #BLOCK} bytes; o último pode sobrar além de {@code size}. */
  InMemoryPdfSource(List<byte[]> blocks, long size) {
    this.blocks = blocks;
    this.size = size;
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
      if (blocks.isEmpty()) {
        throw new IOException("PDF content is closed");
      }
      int offset = (int) (next % BLOCK);
      int length = Math.min(target.remaining(), BLOCK - offset);
      target.put(blocks.get((int) (next / BLOCK)), offset, length);
      next += length;
    }
  }

  @Override
  public void close() {
    blocks = List.of();
  }
}
