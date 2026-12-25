package io.github.okeimind.shared.pdf;

import java.io.IOException;
import org.apache.pdfbox.io.RandomAccessRead;

/**
 * A gramática do trecho que decide qual objeto se vê, em cada revisão: da tabela de referências ao
 * {@code %%EOF}. Cada leitor conserta um byte fora do lugar do seu jeito, e por isso o trecho só é
 * aceito na forma da norma, sem comentário e sem byte nulo.
 *
 * <p>As exceções são formas que quatro leitores mostraram igual, medidas com uma página-isca: a
 * entrada de 19 bytes, com um {@code LF} só; um espaço no fim do cabeçalho da faixa; linhas de
 * comentário entre o dicionário do {@code trailer} e o {@code startxref}; e até {@value
 * #LONGEST_BLANK} bytes em branco depois do último {@code %%EOF}.
 */
final class TableSyntax extends ObjectSyntax {

  private static final int LONGEST_BLANK = 512;

  TableSyntax(RandomAccessRead source, int deepest) {
    super(source, deepest);
  }

  /** Confere a seção em texto e devolve onde está o {@code startxref} dela. */
  long requireTextSection(long start) throws IOException {
    seek(start);
    word("xref");
    lineEnd();
    while (isDigit(current())) {
      digits();
      expect(' ');
      long entries = digits();
      if (current() == ' ') {
        advance();
      }
      lineEnd();
      for (long i = 0; i < entries; i++) {
        entry();
      }
    }
    spaces();
    word("trailer");
    spaces();
    dictionary();
    return requireSectionEnd(true);
  }

  private void entry() throws IOException {
    exactDigits(10);
    expect(' ');
    exactDigits(5);
    expect(' ');
    if (current() != 'n' && current() != 'f') {
      throw malformed();
    }
    advance();
    if (current() == ' ') {
      advance();
      boolean carriageReturn = current() == '\r';
      if (!isLineEnd(current())) {
        throw malformed();
      }
      advance();
      if (carriageReturn && current() == '\n') {
        throw malformed();
      }
    } else {
      if (current() == '\r') {
        advance();
      }
      expect('\n');
    }
  }

  private void exactDigits(int count) throws IOException {
    for (int i = 0; i < count; i++) {
      if (!isDigit(current())) {
        throw malformed();
      }
      advance();
    }
  }

  /** Confere o objeto da tabela em fluxo e devolve onde está o {@code startxref} da seção. */
  long requireStreamSection(long start, long length) throws IOException {
    requireStreamObject(start, length);
    return requireSectionEnd(false);
  }

  /** O objeto da tabela em fluxo. No arquivo híbrido, o fim da seção é o da tabela em texto. */
  void requireStreamObject(long start, long length) throws IOException {
    seek(start);
    objectHeader();
    spaces();
    dictionary();
    spaces();
    word("stream");
    if (current() == '\r') {
      advance();
    }
    expect('\n');
    seek(position() + length);
    if (current() != 'e') {
      lineEnd();
    }
    word("endstream");
    requireSpaces();
    word("endobj");
  }

  private long requireSectionEnd(boolean comments) throws IOException {
    boolean lineEnded = false;
    while (isSpace(current()) || comments && lineEnded && current() == '%') {
      if (current() == '%') {
        commentLine();
      }
      lineEnded = isLineEnd(current());
      advance();
    }
    if (!lineEnded) {
      throw malformed();
    }
    long start = position();
    end();
    return start;
  }

  /** Só letras, algarismos e espaços, até o fim da linha. */
  private void commentLine() throws IOException {
    do {
      advance();
    } while (current() == ' '
        || isDigit(current())
        || current() >= 'A' && current() <= 'Z'
        || current() >= 'a' && current() <= 'z');
    if (!isLineEnd(current())) {
      throw malformed();
    }
  }

  /** Do {@code startxref} ao {@code %%EOF}. A revisão seguinte pode vir logo depois dele. */
  private void end() throws IOException {
    word("startxref");
    lineEnd();
    digits();
    lineEnd();
    word("%%EOF");
  }

  /**
   * Depois do último {@code startxref} o arquivo acaba, com poucos bytes em branco. Só aqui o byte
   * nulo conta como branco, para o arquivo completado com zeros.
   */
  void requireEndOfFile(long start) throws IOException {
    seek(start);
    end();
    for (int i = 0; i < LONGEST_BLANK && super.isSpace(current()); i++) {
      advance();
    }
    if (current() >= 0) {
      throw malformed();
    }
  }

  private void lineEnd() throws IOException {
    if (current() == '\r') {
      advance();
      if (current() == '\n') {
        advance();
      }
    } else {
      expect('\n');
    }
  }

  @Override
  void spaces() throws IOException {
    while (isSpace(current())) {
      advance();
    }
  }

  /** O byte nulo é espaço na norma, mas há leitor que não o trata assim. */
  @Override
  boolean isSpace(int value) {
    return value != 0 && super.isSpace(value);
  }
}
