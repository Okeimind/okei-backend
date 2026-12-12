package io.github.okeimind.ops.logging;

import static io.github.okeimind.ops.logging.LogEvents.event;
import static io.github.okeimind.ops.logging.LogEvents.eventFrom;
import static io.github.okeimind.ops.logging.LogEvents.eventOnThread;
import static io.github.okeimind.ops.logging.LogEvents.parse;
import static io.github.okeimind.ops.logging.LogEvents.withPair;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.spi.LoggingEvent;
import jakarta.servlet.ServletException;
import java.io.IOException;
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

  @Test
  void exceptionMessageInsideTheLogMessageIsReplacedByTheClassName() {
    String token = LogTestData.linkToken();
    String secret = LogTestData.credentialSecret();
    IllegalStateException failure = new IllegalStateException("probe " + token + " " + secret);

    String line =
        formatter.format(
            event(
                "Servlet.service() threw exception [{}] with root cause",
                failure,
                Map.of(),
                failure.getMessage()));

    assertThat(parse(line).get("message").asString())
        .isEqualTo(
            "Servlet.service() threw exception [java.lang.IllegalStateException] with root cause");
    assertThat(line).doesNotContain(token).doesNotContain(secret);
  }

  @Test
  void messagesOfCausesAndSuppressedAreReplacedToo() {
    String token = LogTestData.linkToken();
    String secret = LogTestData.credentialSecret();
    String otp = LogTestData.otp();
    IllegalArgumentException cause = new IllegalArgumentException("secret " + secret);
    IllegalStateException wrapper = new IllegalStateException(cause);
    wrapper.addSuppressed(new UnsupportedOperationException("otp " + otp));
    RuntimeException top = new RuntimeException("token " + token, wrapper);

    String line =
        formatter.format(
            event(
                "failed: {} | {} | {} | otp {}",
                top,
                Map.of(),
                top.getMessage(),
                wrapper.getMessage(),
                cause.getMessage(),
                otp));

    assertThat(parse(line).get("message").asString())
        .isEqualTo(
            "failed: java.lang.RuntimeException | java.lang.IllegalStateException"
                + " | java.lang.IllegalArgumentException | java.lang.UnsupportedOperationException");
    assertThat(line).doesNotContain(token).doesNotContain(secret).doesNotContain(otp);
  }

  @Test
  void messageEqualToTheExceptionMessageBecomesTheClassName() {
    String secret = LogTestData.credentialSecret();
    IllegalStateException failure = new IllegalStateException(secret);

    String line = formatter.format(event(failure.getMessage(), failure, Map.of()));

    assertThat(parse(line).get("message").asString()).isEqualTo("java.lang.IllegalStateException");
    assertThat(line).doesNotContain(secret);
  }

  @Test
  void servletExceptionMessageLoggedByTomcatWithAnUnrelatedRootCauseIsReplaced() {
    String token = LogTestData.linkToken();
    String secret = LogTestData.credentialSecret();
    IOException rootCause = new IOException("disk full");
    ServletException failure = new ServletException("token " + token + " " + secret, rootCause);

    String line =
        formatter.format(
            eventFrom(
                "org.apache.catalina.core.ContainerBase.[Tomcat].[localhost].[/].[dispatcherServlet]",
                "Servlet.service() for servlet [dispatcherServlet] in context with path [] threw"
                    + " exception ["
                    + failure.getMessage()
                    + "] with root cause",
                rootCause));

    assertThat(parse(line).get("message").asString())
        .isEqualTo(
            "Servlet.service() for servlet [dispatcherServlet] in context with path [] threw"
                + " exception [jakarta.servlet.ServletException] with root cause");
    assertThat(line).doesNotContain(token).doesNotContain(secret).doesNotContain("disk full");
  }

  @Test
  void oneLetterExceptionMessageLeavesTheLineReadable() {
    IllegalStateException failure = new IllegalStateException("e");

    String line =
        formatter.format(event("Envelope rejected", failure, Map.of("request_id", "req-4")));

    JsonNode json = parse(line);
    assertThat(json.get("logger").asString())
        .isEqualTo("io.github.okeimind.envelopes.EnvelopeService");
    assertThat(json.get("thread").asString()).isEqualTo("worker-1");
    assertThat(json.get("message").asString()).isEqualTo("Envelope rejected");
    assertThat(json.get("request_id").asString()).isEqualTo("req-4");
    assertThat(json.get("error_stack").asString())
        .startsWith(
            "java.lang.IllegalStateException\n"
                + "\tat io.github.okeimind.ops.logging.AllowlistJsonFormatterTest."
                + "oneLetterExceptionMessageLeavesTheLineReadable(");
  }

  @Test
  void exceptionMessageShorterThanFourCharactersIsNotReplaced() {
    IllegalStateException failure = new IllegalStateException("abc");

    String line = formatter.format(event("step abc failed", failure, Map.of()));

    assertThat(parse(line).get("message").asString()).isEqualTo("step abc failed");
  }

  @Test
  void sixDigitOneTimeCodeAsExceptionMessageIsStillReplaced() {
    String otp = LogTestData.otp();
    IllegalStateException failure = new IllegalStateException(otp);
    AllowlistJsonFormatter withContext =
        new AllowlistJsonFormatter(List.of("message", "attempt", "code"));

    String line =
        formatter.format(event("code {} rejected", failure, Map.of(), failure.getMessage()));
    String contextLine =
        withContext.format(
            withPair(event("Code rejected", failure, Map.of("code", otp)), "attempt", otp));

    assertThat(parse(line).get("message").asString())
        .isEqualTo("code java.lang.IllegalStateException rejected");
    assertThat(parse(contextLine).get("attempt").asString())
        .isEqualTo("java.lang.IllegalStateException");
    assertThat(parse(contextLine).get("code").asString())
        .isEqualTo("java.lang.IllegalStateException");
    assertThat(line).doesNotContain(otp);
    assertThat(contextLine).doesNotContain(otp);
  }

  @Test
  void exceptionMessageInsideTheLoggerOrThreadNameDoesNotChangeThem() {
    IllegalStateException failure = new IllegalStateException("okeimind");
    AllowlistJsonFormatter withStack =
        new AllowlistJsonFormatter(List.of("logger", "thread", "error_stack"));
    JsonNode json =
        parse(withStack.format(eventOnThread("okeimind-worker", "Envelope rejected", failure)));

    assertThat(json.get("logger").asString())
        .isEqualTo("io.github.okeimind.envelopes.EnvelopeService");
    assertThat(json.get("thread").asString()).isEqualTo("okeimind-worker");
    assertThat(json.get("error_stack").asString())
        .contains("\tat io.github.okeimind.ops.logging.AllowlistJsonFormatterTest.");
  }

  /**
   * Limite descrito no README: o {@code toString()} próprio de uma exceção não é a mensagem dela, e
   * o que ele escreve no texto não é trocado.
   */
  @Test
  void ownToStringConcatenatedToTheMessageIsNotReplaced() {
    String secret = LogTestData.credentialSecret();
    IllegalStateException failure =
        new IllegalStateException("lookup failed") {
          @Override
          public String toString() {
            return "LookupFailure[" + secret + "]";
          }
        };

    String line = formatter.format(event("failed: " + failure, failure, Map.of()));

    assertThat(parse(line).get("message").asString()).startsWith("failed: LookupFailure[");
  }

  @Test
  void sameTextFromAnApplicationLoggerIsNotRewritten() {
    String text =
        "Servlet.service() for servlet [a] in context with path [] threw exception [x] with root"
            + " cause";

    assertThat(parse(formatter.format(event(text))).get("message").asString()).isEqualTo(text);
  }
}
