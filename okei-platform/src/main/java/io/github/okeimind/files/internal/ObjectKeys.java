package io.github.okeimind.files.internal;

import java.util.regex.Pattern;

/**
 * Formato da chave do objeto: segmentos separados por {@code /}, cada um com letras ASCII, dígitos,
 * {@code .}, {@code _} ou {@code -}, sem segmento vazio, {@code .} ou {@code ..}, até 1024
 * caracteres. O formato aceita identificadores opacos e recusa espaço, {@code @} e acentos, que
 * aparecem em nome e e-mail.
 */
public final class ObjectKeys {

  static final int MAX_LENGTH = 1024;

  private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._-]+");

  private ObjectKeys() {}

  /** Devolve a chave se ela estiver no formato; senão lança {@link IllegalArgumentException}. */
  public static String requireValid(String key) {
    if (key.isEmpty() || key.length() > MAX_LENGTH) {
      throw new IllegalArgumentException(
          "Object key must have between 1 and " + MAX_LENGTH + " characters");
    }
    for (String segment : key.split("/", -1)) {
      if (!SEGMENT.matcher(segment).matches() || segment.equals(".") || segment.equals("..")) {
        throw new IllegalArgumentException(
            "Object key segments must be non-empty and use only ASCII letters, digits, '.', '_'"
                + " or '-'");
      }
    }
    return key;
  }
}
