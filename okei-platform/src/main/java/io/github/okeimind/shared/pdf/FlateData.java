package io.github.okeimind.shared.pdf;

import java.io.IOException;
import java.io.InputStream;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/** Confere se um conteúdo em Flate está inteiro. */
final class FlateData {

  private static final int DEFLATE = 8;
  private static final int LARGEST_WINDOW = 7;
  private static final int PRESET_DICTIONARY = 0x20;

  private FlateData() {}

  /**
   * Se o cabeçalho é válido e o conteúdo descomprime sem erro até a marca de fim. O filtro do
   * PDFBox não diz: ele pula o cabeçalho e, diante de um erro, devolve o que leu até ali.
   *
   * <p>A soma de verificação no fim não é conferida. Há gerador comum que a escreve errada, e os
   * leitores mostram o mesmo conteúdo.
   */
  static boolean isWhole(InputStream content) throws IOException {
    if (!isHeader(content.read(), content.read())) {
      return false;
    }
    Inflater inflater = new Inflater(true);
    try {
      byte[] input = new byte[8192];
      byte[] output = new byte[8192];
      while (!inflater.finished()) {
        ValueBudget.requireNotInterrupted();
        if (inflater.inflate(output) == 0 && inflater.needsInput() && !inflater.finished()) {
          int read = content.read(input);
          if (read < 0) {
            return false;
          }
          inflater.setInput(input, 0, read);
        }
      }
      return true;
    } catch (DataFormatException e) {
      return false;
    } finally {
      inflater.end();
    }
  }

  private static boolean isHeader(int method, int flags) {
    return flags >= 0
        && (method & 0xF) == DEFLATE
        && method >> 4 <= LARGEST_WINDOW
        && (flags & PRESET_DICTIONARY) == 0
        && (method << 8 | flags) % 31 == 0;
  }
}
