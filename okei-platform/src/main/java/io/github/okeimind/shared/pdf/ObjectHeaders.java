package io.github.okeimind.shared.pdf;

import java.io.IOException;
import java.util.Set;
import org.apache.pdfbox.io.RandomAccessRead;

/**
 * Procura no corpo do arquivo o cabeçalho {@code N G obj} de alguns números, sem interpretar nem
 * decodificar o que vem depois dele.
 */
final class ObjectHeaders {

  private static final int BUFFER = 1 << 16;
  private static final long LARGEST_NUMBER = 9_999_999_999L;

  private enum State {
    OUTSIDE,
    NUMBER,
    AFTER_NUMBER,
    GENERATION,
    AFTER_GENERATION,
    O,
    B
  }

  private final Set<Long> numbers;
  private State state = State.OUTSIDE;
  private long number;
  private long next;

  private ObjectHeaders(Set<Long> numbers) {
    this.numbers = numbers;
  }

  /** Diz se o cabeçalho de algum dos números aparece. Deixa o conteúdo na posição em que estava. */
  static boolean anyIn(RandomAccessRead content, Set<Long> numbers) throws IOException {
    if (numbers.isEmpty()) {
      return false;
    }
    ObjectHeaders search = new ObjectHeaders(numbers);
    long position = content.getPosition();
    try {
      content.seek(0);
      byte[] buffer = new byte[BUFFER];
      for (int read = content.read(buffer, 0, BUFFER);
          read > 0;
          read = content.read(buffer, 0, BUFFER)) {
        for (int i = 0; i < read; i++) {
          if (search.accept(buffer[i])) {
            return true;
          }
        }
      }
      return false;
    } finally {
      content.seek(position);
    }
  }

  private boolean accept(byte value) {
    if (value >= '0' && value <= '9') {
      digit(value - '0');
      return false;
    }
    State before = state;
    state = State.OUTSIDE;
    if (isSpace(value)) {
      space(before);
    } else if (value == 'o' && (before == State.GENERATION || before == State.AFTER_GENERATION)) {
      state = State.O;
    } else if (value == 'b' && before == State.O) {
      state = State.B;
    } else {
      return value == 'j' && before == State.B && numbers.contains(number);
    }
    return false;
  }

  /** Um terceiro número seguido faz do segundo o candidato a número do objeto. */
  private void digit(int digit) {
    switch (state) {
      case NUMBER -> number = append(number, digit);
      case GENERATION -> next = append(next, digit);
      case AFTER_NUMBER -> {
        next = digit;
        state = State.GENERATION;
      }
      case AFTER_GENERATION -> {
        number = next;
        next = digit;
        state = State.GENERATION;
      }
      default -> {
        number = digit;
        state = State.NUMBER;
      }
    }
  }

  private void space(State before) {
    if (before == State.NUMBER || before == State.AFTER_NUMBER) {
      state = State.AFTER_NUMBER;
    } else if (before == State.GENERATION || before == State.AFTER_GENERATION) {
      state = State.AFTER_GENERATION;
    }
  }

  private static long append(long value, int digit) {
    return Math.min(value * 10 + digit, LARGEST_NUMBER + 1);
  }

  /** Os espaços do formato: NUL, tabulação, LF, FF, CR e espaço. */
  private static boolean isSpace(byte value) {
    return value == 0
        || value == '\t'
        || value == '\n'
        || value == '\f'
        || value == '\r'
        || value == ' ';
  }
}
