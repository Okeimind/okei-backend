package io.github.okeimind.shared.pdf.gate;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Resumo do conteúdo de um {@link PdfSource}, lido em blocos. */
final class Digests {

  private static final int BLOCK = 1 << 16;

  private Digests() {}

  static String sha256(PdfSource source) throws IOException {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
    ByteBuffer block = ByteBuffer.allocate(BLOCK);
    for (long position = 0; position < source.size(); position += block.limit()) {
      block.clear().limit((int) Math.min(BLOCK, source.size() - position));
      source.read(position, block);
      digest.update(block.flip());
    }
    return HexFormat.of().formatHex(digest.digest());
  }
}
