package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.ActorType;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.internal.EventHash;
import io.github.okeimind.audit.internal.HashedEvent;
import io.github.okeimind.audit.verify.TrailSource.Checkpoint;
import io.github.okeimind.audit.verify.TrailSource.Event;
import io.github.okeimind.audit.verify.TrailSource.Head;
import io.github.okeimind.audit.verify.TrailSource.Leaf;
import io.github.okeimind.shared.Jcs;
import io.github.okeimind.shared.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Trilha em memória com o {@code append} dos testes de unidade (o mesmo {@link EventHash}) e o
 * montador de checkpoint com as cabeças que avançaram, como o job faria. O relógio é simulado.
 */
public final class MemoryAnchor {

  public static final Instant START = Instant.parse("2026-12-19T10:00:00Z");

  public final InMemoryTrail trail = new InMemoryTrail();
  public final MutableClock clock = new MutableClock(START, ZoneOffset.UTC);
  public final TestStamps stamps = TestStamps.create();
  public final UUID organization = UUID.randomUUID();
  public final UUID account = UUID.randomUUID();

  /** Diferença entre o relógio da TSA e o do job; positiva com a TSA adiantada. */
  public Duration tsaOffset = Duration.ZERO;

  /** Acrescenta um evento ao escopo, encadeado na cabeça, com o instante do relógio. */
  public Event append(String environment, AuditScope scope, Map<String, ?> data) {
    return append(environment, scope, "envelope.viewed", ActorType.OPERATOR, "op-1", data);
  }

  public Event append(
      String environment,
      AuditScope scope,
      String type,
      ActorType actorType,
      String actorId,
      Map<String, ?> data) {
    TreeMap<Long, Event> events = trail.events(environment, scope);
    Head head = trail.heads(environment).getOrDefault(scope, new Head(0, null));
    long seq = head.lastSeq() + 1;
    Instant at = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    @Nullable UUID accountId = scope.type() == AuditScope.Type.ORGANIZATION ? null : account;
    String payload = Jcs.canonicalString(data);
    @SuppressWarnings("unchecked")
    HashedEvent hashed =
        new HashedEvent(
            organization,
            accountId,
            environment,
            scope,
            seq,
            head.lastHash(),
            type,
            at,
            actorType,
            actorId,
            null,
            (Map<String, @Nullable Object>) Jcs.parse(payload));
    String hash = EventHash.of(hashed);
    Event event =
        new Event(
            seq,
            organization,
            accountId,
            head.lastHash(),
            hash,
            type,
            at,
            actorType.value(),
            actorId,
            null,
            payload);
    events.put(seq, event);
    trail.heads(environment).put(scope, new Head(seq, hash));
    return event;
  }

  /** Acrescenta {@code count} eventos simples. */
  public void appendMany(String environment, AuditScope scope, int count) {
    for (int i = 0; i < count; i++) {
      append(environment, scope, Map.of("n", (long) i));
    }
  }

  /** Cabeças do ambiente cujo {@code (escopo, last_seq)} ainda não é folha. */
  public List<AnchorLeaf> advancedHeads(String environment) {
    List<AnchorLeaf> heads = new ArrayList<>();
    trail
        .heads(environment)
        .forEach((scope, head) -> {
          boolean anchored =
              trail.leaves(environment).stream()
                  .anyMatch(l -> l.scope().equals(scope) && l.seq() == head.lastSeq());
          if (head.lastSeq() > 0 && !anchored) {
            heads.add(new AnchorLeaf(scope, head.lastSeq(), head.lastHash()));
          }
        });
    return heads;
  }

  /**
   * Grava o próximo checkpoint do ambiente com as cabeças que avançaram, no instante do relógio.
   */
  public Checkpoint checkpoint(String environment) {
    return checkpoint(environment, advancedHeads(environment));
  }

  public Checkpoint checkpoint(String environment, List<AnchorLeaf> heads) {
    TreeMap<Long, Checkpoint> checkpoints = trail.checkpoints(environment);
    long id = checkpoints.isEmpty() ? 1 : checkpoints.lastKey() + 1;
    String prev =
        checkpoints.isEmpty() ? null : checkpoints.lastEntry().getValue().checkpointHash();
    CheckpointBuilder.Built built =
        CheckpointBuilder.build(
            stamps, environment, id, clock.instant(), clock.instant().plus(tsaOffset), prev, heads);
    put(environment, built);
    return built.row();
  }

  /** Grava o checkpoint montado, trocando o de mesmo id e as folhas dele. */
  public void put(String environment, CheckpointBuilder.Built built) {
    trail.checkpoints(environment).put(built.row().id(), built.row());
    trail.leaves(environment).removeIf(leaf -> leaf.checkpointId() == built.row().id());
    trail.leaves(environment).addAll(built.leaves());
  }

  /** Troca a linha de um checkpoint. */
  public void replace(String environment, Checkpoint row) {
    trail.checkpoints(environment).put(row.id(), row);
  }

  /** Troca uma folha gravada. */
  public void replaceLeaf(String environment, Leaf old, Leaf replacement) {
    List<Leaf> leaves = trail.leaves(environment);
    leaves.set(leaves.indexOf(old), replacement);
  }

  public Leaf leafOf(String environment, long checkpointId, AuditScope scope) {
    return trail.leaves(environment).stream()
        .filter(l -> l.checkpointId() == checkpointId && l.scope().equals(scope))
        .findFirst()
        .orElseThrow();
  }

  public AuditVerifier verifier() {
    return new AuditVerifier(trail, VerifierOptions.defaults(), clock);
  }

  public AuditVerifier verifier(VerifierOptions options) {
    return new AuditVerifier(trail, options, clock);
  }

  public VerificationReport verify(String environment) {
    return verifier().verify(environment, ScopeSelection.all());
  }

  /** Recalcula a cadeia do escopo a partir dos eventos dados, renumerando de 1, e a cabeça. */
  @SuppressWarnings("unchecked")
  public void rewrite(String environment, AuditScope scope, List<Event> edited) {
    TreeMap<Long, Event> events = trail.events(environment, scope);
    events.clear();
    String previous = null;
    long seq = 1;
    for (Event event : edited) {
      HashedEvent hashed =
          new HashedEvent(
              event.organizationId(),
              event.accountId(),
              environment,
              scope,
              seq,
              previous,
              event.type(),
              event.occurredAt(),
              actorType(event.actorType()),
              event.actorId(),
              event.onBehalfOf(),
              (Map<String, @Nullable Object>) Jcs.parse(event.payload()));
      String hash = EventHash.of(hashed);
      events.put(
          seq,
          new Event(
              seq,
              event.organizationId(),
              event.accountId(),
              previous,
              hash,
              event.type(),
              event.occurredAt(),
              event.actorType(),
              event.actorId(),
              event.onBehalfOf(),
              event.payload()));
      previous = hash;
      seq++;
    }
    trail.heads(environment).put(scope, new Head(seq - 1, previous));
  }

  public List<Event> eventsOf(String environment, AuditScope scope) {
    return new ArrayList<>(trail.events(environment, scope).values());
  }

  static ActorType actorType(String value) {
    for (ActorType type : ActorType.values()) {
      if (type.value().equals(value)) {
        return type;
      }
    }
    throw new IllegalArgumentException("unknown actor type");
  }

  /** Evento com outro payload, sem recalcular o hash. */
  public static Event withPayload(Event event, String payload) {
    return new Event(
        event.seq(),
        event.organizationId(),
        event.accountId(),
        event.prevHash(),
        event.hash(),
        event.type(),
        event.occurredAt(),
        event.actorType(),
        event.actorId(),
        event.onBehalfOf(),
        payload);
  }

  /** Evento com outro {@code seq}, sem recalcular nada. */
  public static Event withSeq(Event event, long seq) {
    return new Event(
        seq,
        event.organizationId(),
        event.accountId(),
        event.prevHash(),
        event.hash(),
        event.type(),
        event.occurredAt(),
        event.actorType(),
        event.actorId(),
        event.onBehalfOf(),
        event.payload());
  }
}
