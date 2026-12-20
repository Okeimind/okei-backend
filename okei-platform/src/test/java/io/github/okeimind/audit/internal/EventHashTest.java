package io.github.okeimind.audit.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.ActorType;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.shared.Jcs;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Hash do evento da trilha: vetor fixo conferido com uma segunda implementação da JCS, um campo por
 * vez mudando o hash, números lidos de volta do {@code jsonb} e o instante em milissegundos.
 */
class EventHashTest {

  private static final UUID ORGANIZATION = UUID.fromString("0193a6b0-0000-7000-8000-000000000001");
  private static final UUID ACCOUNT = UUID.fromString("0193a6b0-0000-7000-8000-000000000002");
  private static final UUID OTHER_ACCOUNT = UUID.fromString("0193a6b0-0000-7000-8000-000000000003");
  private static final UUID ENVELOPE = UUID.fromString("0193a6b0-0000-7000-8000-000000000004");
  private static final UUID CREDENTIAL = UUID.fromString("0193a6b0-0000-7000-8000-000000000005");
  private static final String PREVIOUS =
      "6b86b273ff34fce19d6b804eff5a3f5747ada4ea2f1ca0bd6d7e3d0e9d6b3a2c";

  /**
   * Hash do evento de exemplo, conferido com o pacote Python {@code rfc8785} 0.1.4 sobre o arquivo
   * que {@link #sampleEventMatchesTheValueCheckedByASecondImplementation} grava.
   */
  private static final String SAMPLE_HASH =
      "fd868d00c47e0e851160337c55362b0fe9f7a7a57acbcfc8df7c2fc0958d1fd0";

  private static Map<String, @Nullable Object> sampleData() {
    Map<String, @Nullable Object> evidence = new LinkedHashMap<>();
    evidence.put("verified", true);
    evidence.put("type", "otp");
    Map<String, @Nullable Object> data = new LinkedHashMap<>();
    data.put("ua_hmac", "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08");
    data.put("geo", "not_required");
    data.put("evidence", List.of(evidence));
    data.put("attempt", 3L);
    data.put("ratio", 1234.5);
    data.put("big", 1.0E21);
    data.put("small", 1.0E-6);
    data.put("note", "sinal \"verde\"\naçúcar € 😀");
    data.put("missing", null);
    return data;
  }

  static HashedEvent sample() {
    return new HashedEvent(
        ORGANIZATION,
        ACCOUNT,
        "production",
        AuditScope.envelope(ENVELOPE),
        7,
        PREVIOUS,
        "signer.signed",
        Instant.parse("2026-12-07T17:03:22.418Z"),
        ActorType.CREDENTIAL,
        CREDENTIAL.toString(),
        null,
        sampleData());
  }

  @Test
  void sampleEventMatchesTheValueCheckedByASecondImplementation() throws IOException {
    HashedEvent event = sample();
    Path output = Path.of("target", "audit-hash", "event-sample.json");
    Files.createDirectories(output.getParent());
    Files.writeString(
        output,
        JsonMapper.builder().build().writeValueAsString(EventHash.body(event)),
        StandardCharsets.UTF_8);

    assertThat(EventHash.of(event)).isEqualTo(SAMPLE_HASH);
    assertThat(event.hash()).isEqualTo(SAMPLE_HASH);
  }

  @Test
  void hashedBodyHasTheTenantAndEveryFieldAtTheTopLevel() {
    assertThat(EventHash.body(sample()).keySet())
        .containsExactlyInAnyOrder(
            "organization_id",
            "account_id",
            "environment",
            "scope",
            "seq",
            "prev_hash",
            "type",
            "occurred_at",
            "actor",
            "on_behalf_of",
            "data");
    assertThat(EventHash.canonicalText(sample()))
        .startsWith("{\"account_id\":\"" + ACCOUNT + "\",\"actor\":{\"id\":\"" + CREDENTIAL + "\"");
  }

  @Test
  void nullFieldsArePresentAsNull() {
    HashedEvent first =
        new HashedEvent(
            ORGANIZATION,
            null,
            "sandbox",
            AuditScope.organization(ORGANIZATION),
            1,
            null,
            "credential.created",
            Instant.parse("2026-12-07T17:03:22Z"),
            ActorType.OPERATOR,
            CREDENTIAL.toString(),
            null,
            Map.of());

    assertThat(EventHash.canonicalText(first))
        .contains("\"account_id\":null")
        .contains("\"prev_hash\":null")
        .contains("\"on_behalf_of\":null")
        .contains("\"occurred_at\":\"2026-12-07T17:03:22.000Z\"");
  }

  static Stream<Arguments> changes() {
    return Stream.of(
        change("organization_id", e -> copy(e, ORGANIZATION_FIELD, OTHER_ACCOUNT)),
        change("account_id", e -> copy(e, ACCOUNT_FIELD, OTHER_ACCOUNT)),
        change("account_id to null", e -> copy(e, ACCOUNT_FIELD, null)),
        change("environment", e -> copy(e, ENVIRONMENT_FIELD, "sandbox")),
        change("scope id", e -> copy(e, SCOPE_FIELD, AuditScope.envelope(OTHER_ACCOUNT))),
        change("scope type", e -> copy(e, SCOPE_FIELD, AuditScope.account(ENVELOPE))),
        change("seq", e -> copy(e, SEQ_FIELD, 8L)),
        change("prev_hash", e -> copy(e, PREV_FIELD, PREVIOUS.replace('6', '7'))),
        change("type", e -> copy(e, TYPE_FIELD, "signer.refused")),
        change("occurred_at", e -> copy(e, AT_FIELD, Instant.parse("2026-12-07T17:03:22.419Z"))),
        change("actor.type", e -> copy(e, ACTOR_TYPE_FIELD, ActorType.OPERATOR)),
        change("actor.id", e -> copy(e, ACTOR_ID_FIELD, OTHER_ACCOUNT.toString())),
        change("on_behalf_of", e -> copy(e, BEHALF_FIELD, ACCOUNT)),
        change("data.ua_hmac", e -> withData(e, "ua_hmac", "0" + e.data().get("ua_hmac"))),
        change("data.geo", e -> withData(e, "geo", "required")),
        change("data.evidence", e -> withData(e, "evidence", List.of())),
        change("data.attempt", e -> withData(e, "attempt", 4L)),
        change("data.ratio", e -> withData(e, "ratio", 1234.25)),
        change("data.big", e -> withData(e, "big", 1.0E22)),
        change("data.small", e -> withData(e, "small", 1.0E-7)),
        change("data.note", e -> withData(e, "note", "sinal")),
        change("data.missing", e -> withData(e, "missing", false)),
        change("data with a new field", e -> withData(e, "extra", 1L)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("changes")
  void changingOneFieldChangesTheHash(String field, UnaryOperator<HashedEvent> change) {
    HashedEvent original = sample();

    assertThat(EventHash.of(change.apply(original))).isNotEqualTo(EventHash.of(original));
  }

  @Test
  void propertyOrderAndIntegralDoublesDoNotChangeTheHash() {
    Map<String, @Nullable Object> reversed = new LinkedHashMap<>();
    List<Map.Entry<String, @Nullable Object>> entries = List.copyOf(sampleData().entrySet());
    for (int i = entries.size() - 1; i >= 0; i--) {
      reversed.put(entries.get(i).getKey(), entries.get(i).getValue());
    }
    reversed.put("attempt", 3.0);

    assertThat(EventHash.of(withAllData(sample(), reversed))).isEqualTo(EventHash.of(sample()));
  }

  /**
   * O {@code jsonb} guarda o número como {@code numeric} e devolve o texto dele: o inteiro e {@code
   * 1.0} como estão, {@code 1.0E21} por extenso e {@code 5e-324} com todas as casas. A leitura pela
   * JCS dá o mesmo hash do momento do append.
   */
  @Test
  void numbersReadBackFromJsonbGiveTheSameHash() {
    Map<String, @Nullable Object> appended = new LinkedHashMap<>();
    appended.put("integer", 42L);
    appended.put("one", 1.0);
    appended.put("big", 1.0E21);
    appended.put("tiny", 5e-324);
    HashedEvent atAppend = withAllData(sample(), appended);

    String jsonbText =
        "{\"big\": 1000000000000000000000, \"one\": 1, \"tiny\": 0."
            + "0".repeat(323)
            + "5, \"integer\": 42}";
    @SuppressWarnings("unchecked")
    Map<String, @Nullable Object> readBack = (Map<String, @Nullable Object>) Jcs.parse(jsonbText);

    assertThat(EventHash.of(withAllData(sample(), readBack))).isEqualTo(EventHash.of(atAppend));
    assertThat(Jcs.canonicalString(appended))
        .isEqualTo("{\"big\":1e+21,\"integer\":42,\"one\":1,\"tiny\":5e-324}");
  }

  @Test
  void occurredAtIsWrittenInUtcWithMilliseconds() {
    assertThat(EventHash.formatInstant(Instant.parse("2026-12-07T17:03:22Z")))
        .isEqualTo("2026-12-07T17:03:22.000Z");
    assertThat(EventHash.formatInstant(Instant.parse("2026-12-07T17:03:22.500Z")))
        .isEqualTo("2026-12-07T17:03:22.500Z");
    assertThat(
            EventHash.formatInstant(
                Instant.parse("2026-12-07T17:03:22.123456Z")
                    .truncatedTo(java.time.temporal.ChronoUnit.MILLIS)))
        .isEqualTo("2026-12-07T17:03:22.123Z");
  }

  @Test
  void eventWithSubMillisecondInstantOrBrokenChainIsRefused() {
    assertThatThrownBy(() -> copy(sample(), AT_FIELD, Instant.parse("2026-12-07T17:03:22.123456Z")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> copy(sample(), PREV_FIELD, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> copy(sample(), SEQ_FIELD, 1L))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // Cópias com um campo trocado

  private static final int ORGANIZATION_FIELD = 0;
  private static final int ACCOUNT_FIELD = 1;
  private static final int ENVIRONMENT_FIELD = 2;
  private static final int SCOPE_FIELD = 3;
  private static final int SEQ_FIELD = 4;
  private static final int PREV_FIELD = 5;
  private static final int TYPE_FIELD = 6;
  private static final int AT_FIELD = 7;
  private static final int ACTOR_TYPE_FIELD = 8;
  private static final int ACTOR_ID_FIELD = 9;
  private static final int BEHALF_FIELD = 10;

  private static Arguments change(String field, UnaryOperator<HashedEvent> change) {
    return Arguments.of(field, change);
  }

  private static HashedEvent copy(HashedEvent e, int field, @Nullable Object value) {
    Object[] v = {
      e.organizationId(),
      e.accountId(),
      e.environment(),
      e.scope(),
      e.seq(),
      e.prevHash(),
      e.type(),
      e.occurredAt(),
      e.actorType(),
      e.actorId(),
      e.onBehalfOf()
    };
    v[field] = value;
    return new HashedEvent(
        (UUID) v[0],
        (UUID) v[1],
        (String) v[2],
        (AuditScope) v[3],
        (Long) v[4],
        (String) v[5],
        (String) v[6],
        (Instant) v[7],
        (ActorType) v[8],
        (String) v[9],
        (UUID) v[10],
        e.data());
  }

  private static HashedEvent withData(HashedEvent e, String name, @Nullable Object value) {
    Map<String, @Nullable Object> data = new LinkedHashMap<>(e.data());
    data.put(name, value);
    return withAllData(e, data);
  }

  private static HashedEvent withAllData(HashedEvent e, Map<String, @Nullable Object> data) {
    return new HashedEvent(
        e.organizationId(),
        e.accountId(),
        e.environment(),
        e.scope(),
        e.seq(),
        e.prevHash(),
        e.type(),
        e.occurredAt(),
        e.actorType(),
        e.actorId(),
        e.onBehalfOf(),
        data);
  }
}
