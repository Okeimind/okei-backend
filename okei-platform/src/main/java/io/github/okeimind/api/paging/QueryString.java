package io.github.okeimind.api.paging;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Leitura da query string crua da requisição, sem {@code getParameter}: o corpo de formulário nunca
 * entra, e cada nome e cada valor são decodificados uma vez só. {@code %6Cimit} vale {@code limit};
 * {@code %256Cimit} vale o texto {@code %6Cimit}, sem segunda decodificação. O {@code +} vale
 * espaço, como no formulário. Percent-encoding inválido e UTF-8 inválido deixam o nome ou o valor
 * nulo, em vez de trocar o byte por outro caractere.
 */
final class QueryString {

  private QueryString() {}

  /**
   * Um parâmetro da consulta, na ordem em que veio.
   *
   * @param name nome decodificado; nulo quando a codificação é inválida
   * @param value valor decodificado; vazio quando o parâmetro veio sem {@code =}; nulo quando a
   *     codificação é inválida
   */
  record Parameter(@Nullable String name, @Nullable String value) {}

  /**
   * Os parâmetros da query string crua, na ordem; trechos vazios entre dois {@code &} não contam.
   */
  static List<Parameter> parse(@Nullable String query) {
    List<Parameter> parameters = new ArrayList<>();
    if (query == null || query.isEmpty()) {
      return parameters;
    }
    for (String pair : query.split("&", -1)) {
      if (pair.isEmpty()) {
        continue;
      }
      int equals = pair.indexOf('=');
      String name = equals < 0 ? pair : pair.substring(0, equals);
      String value = equals < 0 ? "" : pair.substring(equals + 1);
      parameters.add(new Parameter(decode(name), decode(value)));
    }
    return parameters;
  }

  /** Texto decodificado uma vez, ou nulo quando o percent-encoding ou o UTF-8 são inválidos. */
  static @Nullable String decode(String text) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream(text.length());
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '%') {
        if (i + 2 >= text.length()) {
          return null;
        }
        int high = Character.digit(text.charAt(i + 1), 16);
        int low = Character.digit(text.charAt(i + 2), 16);
        if (high < 0 || low < 0 || !isAscii(text.charAt(i + 1)) || !isAscii(text.charAt(i + 2))) {
          return null;
        }
        bytes.write((high << 4) | low);
        i += 2;
      } else if (c == '+') {
        bytes.write(' ');
      } else if (c < 0x80) {
        bytes.write(c);
      } else {
        // A query string crua chega do Tomcat em ISO-8859-1; byte acima de 0x7F sem
        // percent-encoding não é URL válida.
        return null;
      }
    }
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes.toByteArray()))
          .toString();
    } catch (CharacterCodingException invalid) {
      return null;
    }
  }

  private static boolean isAscii(char c) {
    return c < 0x80;
  }
}
