package io.github.okeimind.idempotency;

import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorCodes;
import io.github.okeimind.shared.ErrorStatus;
import io.github.okeimind.shared.FieldViolation;
import java.util.List;
import java.util.Objects;

/**
 * Valor do cabeçalho {@code Idempotency-Key}: de 1 a 255 caracteres imprimíveis do ASCII (de {@code
 * 0x20} a {@code 0x7E}), sem espaço no começo nem no fim.
 *
 * <p>O {@link #toString()} não mostra o valor, que o integrador pode ter preenchido com algo
 * sensível. O valor também não entra em mensagem de exceção.
 */
public final class IdempotencyKey {

  /** Nome do cabeçalho. */
  public static final String HEADER = "Idempotency-Key";

  /** Tamanho máximo, em caracteres. */
  public static final int MAX_LENGTH = 255;

  static final String INVALID_FORMAT = "invalid_format";
  static final String DUPLICATE = "duplicate_field";
  static final String MESSAGE = "Um ou mais campos são inválidos.";

  private final String value;

  private IdempotencyKey(String value) {
    this.value = value;
  }

  /**
   * Lê o cabeçalho a partir de todos os valores recebidos. Mais de um valor, vazio, longo demais,
   * com caractere de controle ou fora do ASCII, ou com espaço na borda gera 422 {@code
   * validation_failed} no campo {@code Idempotency-Key}.
   *
   * @param values valores do cabeçalho, na ordem em que chegaram; pelo menos um
   */
  public static IdempotencyKey parse(List<String> values) {
    Objects.requireNonNull(values, "values");
    if (values.isEmpty()) {
      throw new IllegalArgumentException("no Idempotency-Key value");
    }
    if (values.size() > 1) {
      throw invalid(DUPLICATE);
    }
    String value = values.getFirst();
    if (value == null || !wellFormed(value)) {
      throw invalid(INVALID_FORMAT);
    }
    return new IdempotencyKey(value);
  }

  /**
   * 422 {@code validation_failed} com {@code invalid_format} no campo {@code Idempotency-Key}, para
   * o valor que nem chegou a ser lido, como o recusado pelo firewall do Spring Security.
   */
  public static DomainException malformed() {
    return invalid(INVALID_FORMAT);
  }

  private static boolean wellFormed(String value) {
    int length = value.length();
    if (length == 0 || length > MAX_LENGTH) {
      return false;
    }
    for (int i = 0; i < length; i++) {
      char c = value.charAt(i);
      if (c < 0x20 || c > 0x7E) {
        return false;
      }
    }
    return value.charAt(0) != ' ' && value.charAt(length - 1) != ' ';
  }

  private static DomainException invalid(String reason) {
    return new DomainException(
        ErrorStatus.UNPROCESSABLE_CONTENT,
        ErrorCodes.VALIDATION_FAILED,
        MESSAGE,
        List.of(new FieldViolation(HEADER, reason)),
        null);
  }

  /** O valor recebido. Não vai para log, métrica nem resposta. */
  public String value() {
    return value;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof IdempotencyKey key && key.value.equals(value);
  }

  @Override
  public int hashCode() {
    return value.hashCode();
  }

  @Override
  public String toString() {
    return "IdempotencyKey[redacted]";
  }
}
