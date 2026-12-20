package io.github.okeimind.shared;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Códigos de erro do kernel e regras de formato dos códigos.
 *
 * <p>Código de erro e motivo de campo são estáveis e escritos em snake_case: letras minúsculas,
 * dígitos e sublinhado, começando por letra. Cada módulo acrescenta os seus códigos.
 */
public final class ErrorCodes {

  /** Corpo ou parâmetro inválido. Sai com status 422 e os campos em {@code fields}. */
  public static final String VALIDATION_FAILED = "validation_failed";

  /** Falha inesperada do servidor. */
  public static final String INTERNAL_ERROR = "internal_error";

  /** Corpo da requisição acima do teto. Sai com status 413, antes da autenticação. */
  public static final String PAYLOAD_TOO_LARGE = "payload_too_large";

  private static final Pattern SNAKE_CASE = Pattern.compile("[a-z][a-z0-9]*(_[a-z0-9]+)*");
  private static final Pattern WORD_BOUNDARY = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])");
  private static final Pattern SEPARATORS = Pattern.compile("[^A-Za-z0-9]+");

  private ErrorCodes() {}

  /** Confere que o código está em snake_case e o devolve. */
  public static String requireValid(String code) {
    if (!SNAKE_CASE.matcher(code).matches()) {
      throw new IllegalArgumentException("error code must be snake_case: " + code);
    }
    return code;
  }

  /**
   * Converte um nome em snake_case: {@code NotBlank} vira {@code not_blank} e {@code
   * email_or_phone_required} fica igual. Devolve {@code fallback} quando não sobra nada válido.
   */
  public static String toSnakeCase(String name, String fallback) {
    String words = WORD_BOUNDARY.matcher(name).replaceAll("_");
    String snake =
        SEPARATORS
            .matcher(words)
            .replaceAll("_")
            .replaceAll("^_+|_+$", "")
            .toLowerCase(Locale.ROOT);
    return SNAKE_CASE.matcher(snake).matches() ? snake : requireValid(fallback);
  }
}
