package io.github.okeimind.api.security;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Conta-alvo da requisição: o parâmetro de consulta {@code account_id}, a única origem. Lida da
 * query string, nunca do corpo, do caminho nem de cabeçalho. Vazio ou fora do formato de
 * identificador, o parâmetro é inválido; repetido, a requisição não diz qual conta o cliente quis,
 * e não vale nem o primeiro nem o último.
 */
final class TargetAccountParameter {

  /** Nome do parâmetro. */
  static final String NAME = "account_id";

  /** Forma canônica do identificador: UUID em minúsculas. */
  private static final Pattern IDENTIFIER =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  private TargetAccountParameter() {}

  /** O que a requisição diz sobre a conta-alvo. */
  sealed interface Target {}

  /** Sem o parâmetro. */
  record Absent() implements Target {}

  /** Um valor, no formato de identificador. */
  record Present(String accountId) implements Target {}

  /** Um valor vazio ou fora do formato, com o motivo do item de {@code fields}. */
  record Invalid(String reason) implements Target {}

  /** O parâmetro mais de uma vez, também com o nome codificado. */
  record Repeated() implements Target {}

  static Target read(HttpServletRequest request) {
    String query = request.getQueryString();
    if (query == null || query.isEmpty()) {
      return new Absent();
    }
    List<@Nullable String> values = new ArrayList<>();
    for (String pair : query.split("&", -1)) {
      int equals = pair.indexOf('=');
      String name = decode(equals < 0 ? pair : pair.substring(0, equals));
      if (NAME.equals(name)) {
        values.add(equals < 0 ? "" : decode(pair.substring(equals + 1)));
      }
    }
    if (values.isEmpty()) {
      return new Absent();
    }
    if (values.size() > 1) {
      return new Repeated();
    }
    String value = values.getFirst();
    if (value == null || !IDENTIFIER.matcher(value).matches()) {
      return new Invalid("invalid_format");
    }
    return new Present(value);
  }

  /** Texto decodificado, ou nulo quando o percent-encoding é inválido. */
  private static @Nullable String decode(String text) {
    try {
      return URLDecoder.decode(text, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }
}
