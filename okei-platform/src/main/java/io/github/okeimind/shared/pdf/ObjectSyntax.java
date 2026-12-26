package io.github.okeimind.shared.pdf;

import java.io.IOException;
import org.apache.pdfbox.io.RandomAccessRead;

/**
 * A gramática dos valores do PDF, sem conserto. O PDFBox aceita dicionário mal fechado, valor que
 * falta e palavra solta, e outro leitor, no mesmo arquivo, refaz a tabela pelo corpo e mostra uma
 * página que a tabela não cita. Esta leitura não cria valor nenhum: só diz onde ele acaba.
 */
class ObjectSyntax {

  private final RandomAccessRead source;
  private final int deepest;

  /** O byte da vez, ou -1 no fim. */
  private int current;

  ObjectSyntax(RandomAccessRead source, int deepest) {
    this.source = source;
    this.deepest = deepest;
  }

  /** Onde acaba o valor que começa aqui, com os espaços que o seguem. */
  final long endOfValue(long start) throws IOException {
    seek(start);
    spaces();
    value(0);
    spaces();
    return position();
  }

  /** A primeira posição, daqui em diante, que não é espaço. */
  final long endOfSpaces(long start) throws IOException {
    seek(start);
    spaces();
    return position();
  }

  final void requireObjectHeader(long start) throws IOException {
    seek(start);
    objectHeader();
  }

  final void objectHeader() throws IOException {
    digits();
    requireSpaces();
    digits();
    requireSpaces();
    word("obj");
    endOfToken();
  }

  private void value(int depth) throws IOException {
    if (depth > deepest) {
      throw ValueBudget.exceeded();
    }
    switch (current) {
      case '/' -> name();
      case '(' -> text();
      case '[' -> array(depth);
      case '<' -> {
        advance();
        if (current == '<') {
          pairs(depth);
        } else {
          hexadecimal();
        }
      }
      case 't' -> keyword("true");
      case 'f' -> keyword("false");
      case 'n' -> keyword("null");
      default -> numberOrReference();
    }
  }

  final void dictionary() throws IOException {
    expect('<');
    pairs(0);
  }

  private void pairs(int depth) throws IOException {
    expect('<');
    spaces();
    while (current != '>') {
      name();
      spaces();
      value(depth + 1);
      spaces();
    }
    word(">>");
  }

  private void array(int depth) throws IOException {
    advance();
    spaces();
    while (current != ']') {
      value(depth + 1);
      spaces();
    }
    advance();
  }

  /** O byte acima de 0x7F pode vir direto, sem {@code #}: a norma só recomenda a troca. */
  private void name() throws IOException {
    expect('/');
    while (isRegular(current)) {
      if (current < '!' || current == 0x7F) {
        throw malformed();
      }
      boolean escaped = current == '#';
      advance();
      if (escaped) {
        int high = Character.digit(current, 16);
        advance();
        int low = Character.digit(current, 16);
        advance();
        if (high < 0 || low < 0 || high + low == 0) {
          throw malformed();
        }
      }
    }
  }

  private void text() throws IOException {
    int open = 0;
    do {
      if (current == '(') {
        open++;
      } else if (current == ')') {
        open--;
      } else if (current == '\\') {
        advance();
      }
      if (current < 0) {
        throw malformed();
      }
      advance();
    } while (open > 0);
  }

  private void hexadecimal() throws IOException {
    while (current != '>') {
      if (Character.digit(current, 16) < 0 && !isSpace(current)) {
        throw malformed();
      }
      advance();
    }
    advance();
  }

  private void keyword(String word) throws IOException {
    word(word);
    endOfToken();
  }

  private void numberOrReference() throws IOException {
    boolean whole = isDigit(current);
    if (current == '+' || current == '-') {
      advance();
    }
    int digits = skipDigits();
    if (current == '.') {
      whole = false;
      advance();
      digits += skipDigits();
    }
    if (digits == 0) {
      throw malformed();
    }
    endOfToken();
    if (whole) {
      long end = position();
      if (!restOfReference()) {
        seek(end);
      }
    }
  }

  /** A geração e o {@code R} depois do primeiro número. Sem eles, o número vale sozinho. */
  private boolean restOfReference() throws IOException {
    spaces();
    if (skipDigits() == 0 || !isSpace(current) && current != '%') {
      return false;
    }
    spaces();
    if (current != 'R') {
      return false;
    }
    advance();
    return !isRegular(current);
  }

  final long digits() throws IOException {
    long value = 0;
    long start = position();
    while (isDigit(current)) {
      value = value * 10 + current - '0';
      advance();
      if (position() - start > 10) {
        throw malformed();
      }
    }
    if (position() == start) {
      throw malformed();
    }
    return value;
  }

  private int skipDigits() throws IOException {
    int count = 0;
    while (isDigit(current)) {
      count = 1;
      advance();
    }
    return count;
  }

  final void word(String word) throws IOException {
    for (int i = 0; i < word.length(); i++) {
      expect(word.charAt(i));
    }
  }

  final void expect(char expected) throws IOException {
    if (current != expected) {
      throw malformed();
    }
    advance();
  }

  private void endOfToken() {
    if (isRegular(current)) {
      throw malformed();
    }
  }

  final void requireSpaces() throws IOException {
    long start = position();
    spaces();
    if (position() == start) {
      throw malformed();
    }
  }

  /** Espaço e comentário, que a norma trata como espaço. */
  void spaces() throws IOException {
    while (isSpace(current) || current == '%') {
      if (current == '%') {
        while (current >= 0 && !isLineEnd(current)) {
          advance();
        }
      } else {
        advance();
      }
    }
  }

  boolean isSpace(int value) {
    return value == 0 || isLineEnd(value) || value == ' ' || value == '\t' || value == '\f';
  }

  static boolean isLineEnd(int value) {
    return value == '\r' || value == '\n';
  }

  static boolean isDigit(int value) {
    return value >= '0' && value <= '9';
  }

  private boolean isRegular(int value) {
    return value >= 0 && !isSpace(value) && "()<>[]{}/%".indexOf(value) < 0;
  }

  final int current() {
    return current;
  }

  final void advance() throws IOException {
    current = source.read();
  }

  final long position() throws IOException {
    return current < 0 ? source.length() : source.getPosition() - 1;
  }

  final void seek(long position) throws IOException {
    if (position < 0 || position > source.length()) {
      throw malformed();
    }
    source.seek(position);
    advance();
  }

  static PdfRefusedException malformed() {
    return new PdfRefusedException(PdfRefusal.MALFORMED);
  }
}
