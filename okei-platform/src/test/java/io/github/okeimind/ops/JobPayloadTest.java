package io.github.okeimind.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JobPayloadTest {

  private enum Channel {
    EMAIL
  }

  @Test
  void acceptsIdsNumbersFlagsInstantsAndConstants() {
    UUID envelopeId = UUID.randomUUID();
    Instant due = Instant.parse("2026-03-02T12:00:00Z");

    JobPayload payload =
        JobPayload.of(
            Map.of(
                "envelopeId",
                envelopeId,
                "attempt",
                3,
                "sequence",
                7L,
                "resend",
                true,
                "dueAt",
                due,
                "channel",
                Channel.EMAIL));

    assertThat(payload.uuid("envelopeId")).isEqualTo(envelopeId);
    assertThat(payload.number("attempt")).isEqualTo(3);
    assertThat(payload.number("sequence")).isEqualTo(7);
    assertThat(payload.flag("resend")).isTrue();
    assertThat(payload.instant("dueAt")).isEqualTo(due);
    assertThat(payload.constant("channel", Channel.class)).isEqualTo(Channel.EMAIL);
  }

  @Test
  void survivesTheRoundTripThroughJson() {
    JobPayload payload =
        JobPayload.of(
            Map.of(
                "envelopeId",
                UUID.randomUUID(),
                "attempt",
                2,
                "resend",
                false,
                "dueAt",
                Instant.parse("2026-03-02T12:00:00Z")));

    assertThat(JobPayload.fromJson(payload.toJson())).isEqualTo(payload);
    assertThat(JobPayload.fromJson(JobPayload.empty().toJson())).isEqualTo(JobPayload.empty());
  }

  @Test
  void refusesFreeTextBecauseItCouldCarryPersonalData() {
    assertThatThrownBy(() -> JobPayload.of(Map.of("recipient", "someone@example.com")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("recipient")
        .hasMessageContaining("java.lang.String")
        .hasMessageNotContaining("example.com");
  }

  @Test
  void refusesTypesOutsideTheAllowedList() {
    for (Object value :
        List.of(new BigDecimal("1.5"), 1.5d, LocalDate.of(2026, 3, 2), new byte[] {1}, 'x')) {
      assertThatThrownBy(() -> JobPayload.of(Map.of("field", value)))
          .as(value.getClass().getName())
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void refusesNullValues() {
    Map<String, Object> values = new HashMap<>();
    values.put("envelopeId", null);

    assertThatThrownBy(() -> JobPayload.of(values)).isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "Envelope", "envelope_id", "envelope-id", "1st", "a b"})
  void refusesFieldNamesOutsideTheFormat(String name) {
    assertThatThrownBy(() -> JobPayload.of(Map.of(name, 1)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void refusesTooManyFields() {
    Map<String, Object> values = new HashMap<>();
    IntStream.range(0, 33).forEach(index -> values.put("field" + index, index));

    assertThatThrownBy(() -> JobPayload.of(values)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void refusesStoredJsonThatIsNotAFlatObject() {
    assertThatThrownBy(() -> JobPayload.fromJson("[1, 2]"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> JobPayload.fromJson("{\"nested\": {\"a\": 1}}"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> JobPayload.fromJson("{\"ratio\": 1.5}"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void toStringShowsOnlyFieldNames() {
    UUID envelopeId = UUID.randomUUID();

    assertThat(JobPayload.of(Map.of("envelopeId", envelopeId)).toString())
        .contains("envelopeId")
        .doesNotContain(envelopeId.toString());
  }
}
