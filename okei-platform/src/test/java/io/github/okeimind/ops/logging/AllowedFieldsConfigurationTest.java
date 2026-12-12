package io.github.okeimind.ops.logging;

import static io.github.okeimind.ops.logging.LogEvents.event;
import static io.github.okeimind.ops.logging.LogEvents.parse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

/**
 * A allowlist vem da propriedade {@code okei.logging.allowed-fields}; sem ela, vale a lista padrão.
 * O formatter é criado com o {@code Environment}, como o encoder do Spring Boot faz.
 */
class AllowedFieldsConfigurationTest {

  private static final String PROPERTY = "okei.logging.allowed-fields";

  /** Espelho da lista padrão: mudar o padrão exige mudar este teste. */
  private static final String[] DEFAULT_FIELDS = {
    "timestamp", "level", "logger", "thread", "message", "request_id", "error_type", "error_stack"
  };

  private static final Map<String, String> MDC =
      Map.of("request_id", "req-1", "tenant_ref", "t-42");

  @Test
  void withoutConfigurationTheOutputHasExactlyTheDefaultFields() {
    AllowlistJsonFormatter formatter = new AllowlistJsonFormatter(new MockEnvironment());

    String line = formatter.format(event("Unhandled exception", new IllegalStateException(), MDC));

    assertThat(formatter.allowedFields()).containsExactly(DEFAULT_FIELDS);
    assertThat(parse(line).propertyNames()).containsExactly(DEFAULT_FIELDS);
  }

  @Test
  void fieldAddedByConfigurationIsWritten() {
    MockEnvironment environment =
        new MockEnvironment()
            .withProperty(PROPERTY, String.join(",", DEFAULT_FIELDS) + ",tenant_ref");
    AllowlistJsonFormatter formatter = new AllowlistJsonFormatter(environment);

    String line = formatter.format(event("Envelope created", null, MDC));

    assertThat(parse(line).get("tenant_ref").asString()).isEqualTo("t-42");
  }

  @Test
  void fieldRemovedByConfigurationIsNotWritten() {
    MockEnvironment environment =
        new MockEnvironment()
            .withProperty(
                PROPERTY, "timestamp, level, logger, message, request_id, error_type, error_stack");
    AllowlistJsonFormatter formatter = new AllowlistJsonFormatter(environment);

    String line = formatter.format(event("Envelope created", null, MDC));

    assertThat(parse(line).propertyNames())
        .containsExactly("timestamp", "level", "logger", "message", "request_id")
        .doesNotContain("thread");
  }

  @Test
  void configuredListIsTrimmedAndWithoutRepetition() {
    MockEnvironment environment =
        new MockEnvironment().withProperty(PROPERTY, " message , level,, message ");

    assertThat(new AllowlistJsonFormatter(environment).allowedFields())
        .containsExactly("message", "level");
  }

  @Test
  void configuredListAsIndexedPropertiesIsRead() {
    MockEnvironment environment =
        new MockEnvironment()
            .withProperty(PROPERTY + "[0]", "level")
            .withProperty(PROPERTY + "[1]", "message");

    assertThat(new AllowlistJsonFormatter(environment).allowedFields())
        .containsExactly("level", "message");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", " , ,"})
  void configuredListWithoutAnyFieldStopsTheStartup(String value) {
    MockEnvironment environment = new MockEnvironment().withProperty(PROPERTY, value);

    assertThatThrownBy(() -> new AllowlistJsonFormatter(environment))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(PROPERTY);
  }
}
