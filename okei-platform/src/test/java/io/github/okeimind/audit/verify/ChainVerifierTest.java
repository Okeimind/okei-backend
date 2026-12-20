package io.github.okeimind.audit.verify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.ActorType;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.internal.HashedEvent;
import io.github.okeimind.audit.verify.TrailSource.Event;
import io.github.okeimind.audit.verify.TrailSource.Head;
import io.github.okeimind.shared.Jcs;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Cadeia de um escopo, sem checkpoints, sobre a trilha em memória: cada adulteração aponta o
 * primeiro registro inválido com o motivo, e o controle com a cadeia íntegra passa antes de cada
 * ataque.
 */
class ChainVerifierTest {

  private static final String ENV = "production";

  private MemoryAnchor anchor;
  private AuditScope scope;

  @BeforeEach
  void chainOfEight() {
    anchor = new MemoryAnchor();
    scope = AuditScope.envelope(UUID.randomUUID());
    for (int i = 1; i <= 8; i++) {
      anchor.append(ENV, scope, Map.of("step", (long) i, "label", "evento " + i));
      anchor.clock.advance(Duration.ofSeconds(1));
    }
    assertThat(chain().passed()).as("controle: cadeia íntegra").isTrue();
  }

  private ChainResult chain() {
    return new ChainVerifier(anchor.trail, VerifierOptions.defaults(), anchor.clock)
        .verify(ENV, scope);
  }

  private TreeMap<Long, Event> events() {
    return anchor.trail.events(ENV, scope);
  }

  private static void assertFirstInvalid(ChainResult result, long seq, Reason reason) {
    assertThat(result.passed()).isFalse();
    assertThat(result.firstInvalid()).hasValueSatisfying(f -> assertThat(f.seq()).isEqualTo(seq));
    assertThat(result.findings())
        .filteredOn(f -> f.seq() == seq)
        .extracting(Finding::reason)
        .contains(reason);
    assertThat(result.chainBrokenFrom()).isEqualTo(seq);
  }

  @Test
  void intactChainPassesAndReachesTheHead() {
    ChainResult result = chain();
    assertThat(result.lastSeq()).isEqualTo(8);
    assertThat(result.intactThrough()).isEqualTo(8);
    assertThat(result.findings()).isEmpty();
  }

  @Test
  void alteringTheFifthEventPointsAtTheFifth() {
    events().put(5L, MemoryAnchor.withPayload(events().get(5L), "{\"step\":55}"));

    assertFirstInvalid(chain(), 5, Reason.HASH_MISMATCH);
  }

  @Test
  void deletedEventIsASeqGapAtIt() {
    events().remove(4L);

    assertFirstInvalid(chain(), 4, Reason.SEQ_GAP);
  }

  @Test
  void forgedEventThatPointsRightAtThePreviousBreaksAtTheNext() {
    List<Event> shifted = new ArrayList<>(events().values());
    events().clear();
    for (Event event : shifted) {
      long seq = event.seq() >= 4 ? event.seq() + 1 : event.seq();
      events().put(seq, MemoryAnchor.withSeq(event, seq));
    }
    // O forjado no seq 4 aponta certo para o 3 e tem o hash certo, calculado pelo atacante
    Event third = shifted.get(2);
    String payload = "{\"forged\":true}";
    String hash =
        new HashedEvent(
                third.organizationId(),
                third.accountId(),
                ENV,
                scope,
                4,
                third.hash(),
                third.type(),
                third.occurredAt(),
                ActorType.OPERATOR,
                third.actorId(),
                null,
                Map.of("forged", true))
            .hash();
    events()
        .put(
            4L,
            new Event(
                4,
                third.organizationId(),
                third.accountId(),
                third.hash(),
                hash,
                third.type(),
                third.occurredAt(),
                third.actorType(),
                third.actorId(),
                null,
                payload));
    anchor.trail.heads(ENV).put(scope, new Head(9, events().get(9L).hash()));

    ChainResult result = chain();
    assertThat(result.findings()).noneMatch(f -> f.seq() == 4);
    assertFirstInvalid(result, 5, Reason.PREV_HASH_MISMATCH);
  }

  @Test
  void swappingTheFourthAndFifthPointsAtTheFourth() {
    Event fourth = events().get(4L);
    Event fifth = events().get(5L);
    events().put(4L, MemoryAnchor.withSeq(fifth, 4));
    events().put(5L, MemoryAnchor.withSeq(fourth, 5));

    assertFirstInvalid(chain(), 4, Reason.PREV_HASH_MISMATCH);
  }

  @Test
  void alteringTheActorOnBehalfOfOrTypeIsAHashMismatch() {
    Event fourth = events().get(4L);
    List<Event> variants =
        List.of(
            changed(fourth, "signer.signed", fourth.actorType(), fourth.actorId(), null),
            changed(fourth, fourth.type(), "credential", fourth.actorId(), null),
            changed(fourth, fourth.type(), fourth.actorType(), "op-2", null),
            changed(fourth, fourth.type(), fourth.actorType(), fourth.actorId(), anchor.account));
    for (Event variant : variants) {
      events().put(4L, variant);
      assertFirstInvalid(chain(), 4, Reason.HASH_MISMATCH);
      events().put(4L, fourth);
      assertThat(chain().passed()).isTrue();
    }
  }

  private static Event changed(
      Event event, String type, String actorType, String actorId, UUID onBehalfOf) {
    return new Event(
        event.seq(),
        event.organizationId(),
        event.accountId(),
        event.prevHash(),
        event.hash(),
        type,
        event.occurredAt(),
        actorType,
        actorId,
        onBehalfOf,
        event.payload());
  }

  @Test
  void changedSeqKeepsNoSilentGap() {
    Event eighth = events().remove(8L);
    events().put(9L, MemoryAnchor.withSeq(eighth, 9));

    assertFirstInvalid(chain(), 8, Reason.SEQ_GAP);
  }

  @Test
  void headAheadOfTheLastEventIsASeqGapAfterIt() {
    Head head = anchor.trail.heads(ENV).get(scope);
    anchor.trail.heads(ENV).put(scope, new Head(head.lastSeq() + 5, head.lastHash()));

    assertFirstInvalid(chain(), 9, Reason.SEQ_GAP);
  }

  @Test
  void headWithAnotherHashIsAHeadMismatch() {
    anchor.trail.heads(ENV).put(scope, new Head(8, "ab".repeat(32)));

    assertFirstInvalid(chain(), 8, Reason.HEAD_MISMATCH);
  }

  @Test
  void headBehindTheLastEventIsAHeadMismatch() {
    anchor.trail.heads(ENV).put(scope, new Head(7, events().get(7L).hash()));

    assertFirstInvalid(chain(), 8, Reason.HEAD_MISMATCH);
  }

  @Test
  void eventsWithoutHeadAreAHeadMismatch() {
    anchor.trail.heads(ENV).remove(scope);

    assertFirstInvalid(chain(), 8, Reason.HEAD_MISMATCH);
  }

  @Test
  void chainOfAnotherScopeOrEnvironmentPastedHereIsAHashMismatch() {
    AuditScope other = AuditScope.envelope(UUID.randomUUID());
    anchor.appendMany(ENV, other, 8);
    anchor.appendMany("sandbox", scope, 8);
    for (TreeMap<Long, Event> pasted :
        List.of(anchor.trail.events(ENV, other), anchor.trail.events("sandbox", scope))) {
      TreeMap<Long, Event> original = new TreeMap<>(events());
      events().clear();
      events().putAll(pasted);
      anchor.trail.heads(ENV).put(scope, new Head(8, pasted.lastEntry().getValue().hash()));

      assertFirstInvalid(chain(), 1, Reason.HASH_MISMATCH);

      events().clear();
      events().putAll(original);
      anchor.trail.heads(ENV).put(scope, new Head(8, original.lastEntry().getValue().hash()));
      assertThat(chain().passed()).isTrue();
    }
  }

  @Test
  void payloadWithTheKeysReorderedHasTheSameJcsAndPasses() {
    Event third = events().get(3L);
    events().put(3L, MemoryAnchor.withPayload(third, "{\"step\" : 3.0, \"label\" : \"evento 3\"}"));

    assertThat(chain().passed()).isTrue();
  }

  @Test
  void payloadWhoseJcsDiffersIsAHashMismatch() {
    Event third = events().get(3L);
    for (String payload :
        List.of(
            "{\"label\":\"evento 3\",\"step\":3.0000001}",
            "{\"label\":\"evento 3 \",\"step\":3}",
            "{\"label\":\"evento 3\",\"step\":\"3\"}",
            "{\"label\":\"evento 3\",\"step\":3,\"extra\":null}",
            "[\"evento 3\",3]",
            "{\"label\":\"evento 3\",\"label\":\"evento 3\",\"step\":3}",
            "nao e json")) {
      events().put(3L, MemoryAnchor.withPayload(third, payload));
      assertFirstInvalid(chain(), 3, Reason.HASH_MISMATCH);
    }
  }

  @Test
  void unicodeAndNumbersAtTheEdgesVerifyWithoutFalsePositives() {
    AuditScope edges = AuditScope.envelope(UUID.randomUUID());
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("emoji", "😀 assinatura 🔒");
    data.put("combining", "á è");
    data.put("separators", "linha paragrafo fim");
    data.put("controls", "\u0001\u001f\t\n\"\\");
    data.put("€😀", "chave com unicode");
    data.put("bmp_edge", "￿");
    data.put("max_safe", 9_007_199_254_740_991L);
    data.put("min_safe", -9_007_199_254_740_991L);
    data.put("tiny", 5e-324);
    data.put("huge", 1.7976931348623157e308);
    data.put("big", 1.0e21);
    data.put("one_point_zero", 1.0);
    data.put("negative_zero", -0.0);
    data.put("nested", Map.of("list", List.of(0L, -1L, 0.1, "ção")));
    anchor.append(ENV, edges, data);
    anchor.append(ENV, edges, Map.of());
    // O payload lido de volta do banco: texto em outra forma, mesmos valores
    Event first = anchor.trail.events(ENV, edges).get(1L);
    String reread =
        first
            .payload()
            .replace("9007199254740991", "9007199254740991.0")
            .replace("1e+21", "1000000000000000000000")
            .replace("5e-324", "4.9406564584124654E-324");
    anchor.trail.events(ENV, edges).put(1L, MemoryAnchor.withPayload(first, reread));

    ChainResult result =
        new ChainVerifier(anchor.trail, VerifierOptions.defaults(), anchor.clock)
            .verify(ENV, edges);

    assertThat(reread).isNotEqualTo(first.payload());
    assertThat(Jcs.canonicalString(Jcs.parse(reread))).isEqualTo(first.payload());
    assertThat(result.passed()).isTrue();
  }

  @Test
  void eventRowThatTheAppendNeverWritesIsAHashMismatch() {
    Event fourth = events().get(4L);
    events().put(4L, changed(fourth, fourth.type(), "robot", fourth.actorId(), null));
    assertFirstInvalid(chain(), 4, Reason.HASH_MISMATCH);

    events()
        .put(
            4L,
            new Event(
                4,
                fourth.organizationId(),
                fourth.accountId(),
                fourth.prevHash(),
                fourth.hash(),
                fourth.type(),
                fourth.occurredAt().plusNanos(1000),
                fourth.actorType(),
                fourth.actorId(),
                null,
                fourth.payload()));
    assertFirstInvalid(chain(), 4, Reason.HASH_MISMATCH);
  }

  @Test
  void pagesOfOneEventGiveTheSameResult() {
    events().put(5L, MemoryAnchor.withPayload(events().get(5L), "{\"step\":55}"));
    ChainResult whole = chain();

    ChainResult paged =
        new ChainVerifier(anchor.trail, VerifierOptions.defaults().withPageSize(1), anchor.clock)
            .verify(ENV, scope);

    assertThat(paged).isEqualTo(whole);
    assertThat(anchor.trail.largestPage).isLessThanOrEqualTo(8);
  }

  @Test
  void timeLimitStopsTheVerificationAndItDoesNotPass() {
    TickingSource ticking = new TickingSource(anchor);
    ChainResult result =
        new ChainVerifier(
                ticking,
                VerifierOptions.defaults().withPageSize(2).withTimeLimit(Duration.ofMinutes(2)),
                anchor.clock)
            .verify(ENV, scope);

    assertThat(result.complete()).isFalse();
    assertThat(result.passed()).isFalse();
    assertThat(result.lastSeq()).isLessThan(8);
  }

  @Test
  void unknownEnvironmentIsRefused() {
    assertThatThrownBy(() ->
            new ChainVerifier(anchor.trail, VerifierOptions.defaults(), anchor.clock)
                .verify("local", scope))
        .isInstanceOf(AuditVerificationException.class)
        .hasMessage("audit verification failed: UNKNOWN_ENVIRONMENT");
  }

  /** Fonte que avança o relógio um minuto a cada página de eventos. */
  static final class TickingSource extends DelegatingSource {

    private final MemoryAnchor anchor;

    TickingSource(MemoryAnchor anchor) {
      super(anchor.trail);
      this.anchor = anchor;
    }

    @Override
    public List<Event> events(String environment, AuditScope scope, long afterSeq, int limit) {
      anchor.clock.advance(Duration.ofMinutes(1));
      return super.events(environment, scope, afterSeq, limit);
    }
  }
}
