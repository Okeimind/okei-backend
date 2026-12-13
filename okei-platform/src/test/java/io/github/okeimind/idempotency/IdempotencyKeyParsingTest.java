package io.github.okeimind.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.FieldViolation;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Formato do cabeçalho {@code Idempotency-Key}: de 1 a 255 caracteres imprimíveis do ASCII, sem
 * espaço na borda, um valor só. Cada recusa é 422 {@code validation_failed} no campo do cabeçalho,
 * e nem a mensagem, nem o campo, nem o {@code toString()} trazem o valor.
 */
class IdempotencyKeyParsingTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "a",
        "0193b6a0-7c4e-7d2a-9f10-2b3c4d5e6f70",
        "pedido 42 do lote 7",
        "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~",
        "x y"
      })
  void acceptsPrintableAsciiWithoutSpacesAtTheEdges(String value) {
    assertThat(IdempotencyKey.parse(List.of(value)).value()).isEqualTo(value);
  }

  @Test
  void acceptsTheMaximumLength() {
    String value = "k".repeat(IdempotencyKey.MAX_LENGTH);
    assertThat(IdempotencyKey.parse(List.of(value)).value()).hasSize(255);
  }

  static Stream<Arguments> malformed() {
    List<Arguments> cases = new ArrayList<>();
    cases.add(Arguments.of("vazio", ""));
    cases.add(Arguments.of("longo demais", "k".repeat(256)));
    cases.add(Arguments.of("muito longo", "k".repeat(10_000)));
    cases.add(Arguments.of("espaço no começo", " chave"));
    cases.add(Arguments.of("espaço no fim", "chave "));
    cases.add(Arguments.of("só espaço", " "));
    cases.add(Arguments.of("tabulação", "cha\tve"));
    cases.add(Arguments.of("quebra de linha", "cha\nve"));
    cases.add(Arguments.of("retorno de carro", "chave\r"));
    cases.add(Arguments.of("nulo", "cha\u0000ve"));
    cases.add(Arguments.of("DEL", "chave\u007f"));
    cases.add(Arguments.of("controle C1", "chave\u0085"));
    cases.add(Arguments.of("acento", "chavé"));
    cases.add(Arguments.of("espaço sem quebra", "cha ve"));
    cases.add(Arguments.of("espaço estreito", "cha ve"));
    cases.add(Arguments.of("largura total", "ｃｈａｖｅ"));
    cases.add(Arguments.of("emoji", "chave🔑"));
    cases.add(Arguments.of("surrogate isolado", "chave\uD83D"));
    return cases.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("malformed")
  void malformedValueIsRefusedWithValidationFailed(String description, String value) {
    assertRefused(List.of(value), "invalid_format", value);
  }

  @Test
  void repeatedHeaderIsRefusedWithoutTakingTheFirstOrTheLast() {
    assertRefused(List.of("primeira", "segunda"), "duplicate_field", "primeira");
    assertRefused(List.of("igual", "igual"), "duplicate_field", "igual");
    assertRefused(List.of("valida", ""), "duplicate_field", "valida");
  }

  @Test
  void absentHeaderIsNotParsed() {
    assertThatThrownBy(() -> IdempotencyKey.parse(List.of()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void toStringHidesTheValue() {
    String value = "segredo-" + System.nanoTime();
    IdempotencyKey key = IdempotencyKey.parse(List.of(value));
    assertThat(key.toString()).doesNotContain(value).isEqualTo("IdempotencyKey[redacted]");
  }

  private static void assertRefused(List<String> values, String reason, String value) {
    assertThatThrownBy(() -> IdempotencyKey.parse(values))
        .isInstanceOfSatisfying(
            DomainException.class,
            refused -> {
              assertThat(refused.status().httpStatus()).isEqualTo(422);
              assertThat(refused.code()).isEqualTo("validation_failed");
              assertThat(refused.fields())
                  .containsExactly(new FieldViolation("Idempotency-Key", reason));
              if (!value.isBlank()) {
                assertThat(refused.getMessage()).doesNotContain(value);
              }
              assertThat(refused.getCause()).isNull();
            });
  }
}
