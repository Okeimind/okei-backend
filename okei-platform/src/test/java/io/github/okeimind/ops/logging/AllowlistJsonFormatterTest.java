package io.github.okeimind.ops.logging;

import static io.github.okeimind.ops.logging.LogEvents.event;
import static io.github.okeimind.ops.logging.LogEvents.parse;
import static io.github.okeimind.ops.logging.LogEvents.withPair;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.spi.LoggingEvent;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Saída do formatter: uma linha JSON, só campos da allowlist, nada de mensagem de exceção. */
class AllowlistJsonFormatterTest {

  private final AllowlistJsonFormatter formatter =
      new AllowlistJsonFormatter(LogFields.DEFAULT_ALLOWED);

  @Test
  void eventIsOneJsonLineWithTheEventFields() {
    String line = formatter.format(event("Envelope created\nsecond line"));

    assertThat(line).endsWith("\n");
    assertThat(line.strip()).doesNotContain("\n");
    JsonNode json = parse(line);
    assertThat(json.get("timestamp").asString()).isEqualTo("2026-12-11T13:15:30.123Z");
    assertThat(json.get("level").asString()).isEqualTo("INFO");
    assertThat(json.get("logger").asString())
        .isEqualTo("io.github.okeimind.envelopes.EnvelopeService");
    assertThat(json.get("thread").asString()).isEqualTo("worker-1");
    assertThat(json.get("message").asString()).isEqualTo("Envelope created\nsecond line");
    assertThat(json.get("request_id").asString()).isEqualTo("req-1");
  }

  @Test
  void mdcKeyOutsideTheAllowlistDoesNotBecomeAField() {
    String secret = LogTestData.credentialSecret();

    String line =
        formatter.format(
            event("Credential checked", null, Map.of("request_id", "req-2", "api_key", secret)));

    assertThat(parse(line).propertyNames()).doesNotContain("api_key");
    assertThat(line).doesNotContain(secret);
  }

  @Test
  void structuredArgumentOutsideTheAllowlistDoesNotBecomeAField() {
    String token = LogTestData.linkToken();
    String otp = LogTestData.otp();
    LoggingEvent event = withPair(event("Signing link opened"), "token", token);
    withPair(event, "otp", otp);

    String line = formatter.format(event);

    assertThat(parse(line).propertyNames()).doesNotContain("token", "otp");
    assertThat(line).doesNotContain(token).doesNotContain(otp);
  }

  @Test
  void argumentWithoutPlaceholderDoesNotReachTheOutput() {
    String token = LogTestData.linkToken();

    String line = formatter.format(event("Signing link opened", null, Map.of(), token));

    assertThat(line).doesNotContain(token);
  }

  @Test
  void pairWithAnAllowedNameIsWrittenAndMasked() {
    String phone = LogTestData.phone();
    AllowlistJsonFormatter withDestination =
        new AllowlistJsonFormatter(List.of("message", "destination"));

    String line = withDestination.format(withPair(event("Code sent"), "destination", phone));

    assertThat(parse(line).get("destination").asString())
        .isEqualTo("+***********" + phone.substring(phone.length() - 2));
    assertThat(line).doesNotContain(phone.substring(1));
  }

  @Test
  void messageWithEmailAndPhoneIsMasked() {
    String email = LogTestData.email();
    String phone = LogTestData.phone();

    String line =
        formatter.format(event("Invitation sent to {} and {}", null, Map.of(), email, phone));

    String message = parse(line).get("message").asString();
    assertThat(message).startsWith("Invitation sent to s***@***.com and +***********");
    assertThat(line).doesNotContain(email).doesNotContain(phone.substring(1));
  }

  @Test
  void exceptionIsWrittenWithClassAndStackButWithoutMessages() {
    String token = LogTestData.linkToken();
    String secret = LogTestData.credentialSecret();
    String otp = LogTestData.otp();
    IllegalArgumentException cause = new IllegalArgumentException("bad token " + token);
    IllegalStateException failure = new IllegalStateException("lookup failed for " + otp, cause);
    failure.addSuppressed(new UnsupportedOperationException("secret " + secret));

    String line =
        formatter.format(event("Unhandled exception", failure, Map.of("request_id", "req-3")));

    JsonNode json = parse(line);
    assertThat(json.get("error_type").asString()).isEqualTo("java.lang.IllegalStateException");
    String stack = json.get("error_stack").asString();
    assertThat(stack)
        .startsWith("java.lang.IllegalStateException\n")
        .contains("\tat io.github.okeimind.ops.logging.AllowlistJsonFormatterTest.")
        .contains("Caused by: java.lang.IllegalArgumentException\n")
        .contains("Suppressed: java.lang.UnsupportedOperationException\n");
    assertThat(line).doesNotContain(token).doesNotContain(secret).doesNotContain(otp);
  }

  @Test
  void circularCauseIsWrittenWithoutItsMessage() {
    String token = LogTestData.linkToken();
    IllegalStateException first = new IllegalStateException("first " + token);
    IllegalArgumentException second = new IllegalArgumentException("second " + token, first);
    first.initCause(second);

    String line = formatter.format(event("Unhandled exception", first, Map.of()));

    assertThat(parse(line).get("error_stack").asString()).contains("CIRCULAR REFERENCE");
    assertThat(line).doesNotContain(token);
  }

  @Test
  void eventWithoutExceptionHasNoErrorFields() {
    JsonNode json = parse(formatter.format(event("Envelope created")));

    assertThat(json.has("error_type")).isFalse();
    assertThat(json.has("error_stack")).isFalse();
  }
}
