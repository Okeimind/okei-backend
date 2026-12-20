package io.github.okeimind.privacy.crypto;

import java.util.Locale;

/** CPFs fictícios válidos, gerados por código a partir de um índice, com os dígitos conferidos. */
final class Cpfs {

  private Cpfs() {}

  /** CPF de 11 dígitos com a base {@code 900} seguida do índice em 6 dígitos. */
  static String of(int index) {
    String base = String.format(Locale.ROOT, "900%06d", index);
    int[] digits = new int[11];
    for (int i = 0; i < 9; i++) {
      digits[i] = base.charAt(i) - '0';
    }
    digits[9] = checkDigit(digits, 9);
    digits[10] = checkDigit(digits, 10);
    StringBuilder cpf = new StringBuilder(11);
    for (int digit : digits) {
      cpf.append(digit);
    }
    return cpf.toString();
  }

  private static int checkDigit(int[] digits, int length) {
    int sum = 0;
    for (int i = 0; i < length; i++) {
      sum += digits[i] * (length + 1 - i);
    }
    int rest = sum % 11;
    return rest < 2 ? 0 : 11 - rest;
  }
}
