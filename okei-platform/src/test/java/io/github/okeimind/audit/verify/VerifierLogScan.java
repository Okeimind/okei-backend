package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.ActorType;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.TrailSource.Checkpoint;
import io.github.okeimind.audit.verify.TrailSource.Event;
import io.github.okeimind.audit.verify.TrailSource.Head;
import io.github.okeimind.audit.verify.TrailSource.Leaf;
import io.github.okeimind.ops.CapturedLogs;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Caminhos de falha do verificador para a varredura de log: cadeia quebrada (alterar, apagar,
 * trocar, cabeça adiantada e trocada, escopo de outra conta), checkpoint que não confere
 * (encadeamento, hash, folhas, raiz, prova, carimbo ilegível, resumo de outro hash, janela, ordem),
 * reescrita consistente, escopo apagado, folha de outro ambiente, lacuna e evento retroativo, e a
 * conexão fora de transação de leitura. Cada caso leva canários no payload, no tipo, no ator e no
 * token do carimbo. Guarda as linhas de log, os relatórios e o texto das exceções.
 */
public final class VerifierLogScan {

  private static final String ENV = "production";

  public final List<String> lines = new ArrayList<>();
  public final List<String> reports = new ArrayList<>();
  public final List<String> exceptionTexts = new ArrayList<>();
  public final Map<String, String> canaries = new LinkedHashMap<>();
  public final List<String> tenantIds = new ArrayList<>();

  /** Id da conta usada como escopo {@code account}: o id do escopo é o da conta. */
  public String accountScopeId = "";

  /** Relatório do escopo de conta reprovado, que traz o id do escopo. */
  public String accountScopeReport = "";

  public int failedReports;

  public static VerifierLogScan run() {
    VerifierLogScan scan = new VerifierLogScan();
    try (CapturedLogs captured = CapturedLogs.start()) {
      scan.exercise();
      scan.lines.addAll(captured.lines());
    }
    return scan;
  }

  private MemoryAnchor anchor;
  private AuditScope target;
  private AuditScope other;

  private void fixture() {
    anchor = new MemoryAnchor();
    tenantIds.add(anchor.organization.toString());
    tenantIds.add(anchor.account.toString());
    target = AuditScope.envelope(UUID.randomUUID());
    other = AuditScope.envelope(UUID.randomUUID());
    for (AuditScope scope : List.of(target, other)) {
      for (int i = 0; i < 4; i++) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("email", canaries.get("email"));
        data.put("name", canaries.get("name"));
        data.put("phone", canaries.get("phone"));
        data.put("n", (long) i);
        anchor.append(
            ENV, scope, canaries.get("type"), ActorType.SIGNER, canaries.get("actor"), data);
      }
    }
    anchor.checkpoint(ENV);
    anchor.clock.advance(Duration.ofMinutes(30));
    anchor.append(ENV, target, Map.of("note", canaries.get("name")));
    anchor.checkpoint(ENV);
  }

  private void exercise() {
    canaries.put(
        "email", "canario." + UUID.randomUUID().toString().substring(0, 8) + "@example.com");
    canaries.put("name", "Canario " + UUID.randomUUID().toString().substring(0, 8));
    canaries.put("phone", "+55 71 9" + (10_000_000 + (int) (Math.random() * 80_000_000)));
    canaries.put("type", "canary.t" + UUID.randomUUID().toString().substring(0, 6));
    canaries.put("actor", "canary-actor-" + UUID.randomUUID().toString().substring(0, 8));
    canaries.put("token", "CANARIO-TOKEN-" + UUID.randomUUID());

    List<Consumer<MemoryAnchor>> attacks = new ArrayList<>();
    attacks.add(a -> events(a).put(2L, MemoryAnchor.withPayload(events(a).get(2L), payload())));
    attacks.add(a -> events(a).remove(3L));
    attacks.add(a -> {
      Event second = events(a).get(2L);
      events(a).put(2L, MemoryAnchor.withSeq(events(a).get(3L), 2));
      events(a).put(3L, MemoryAnchor.withSeq(second, 3));
    });
    attacks.add(
        a -> a.trail.heads(ENV).put(target, new Head(10, events(a).lastEntry().getValue().hash())));
    attacks.add(a -> a.trail.heads(ENV).put(target, new Head(5, "ab".repeat(32))));
    attacks.add(a -> {
      List<Event> moved = new ArrayList<>();
      for (Event e : events(a).values()) {
        moved.add(
            new Event(
                e.seq(),
                e.organizationId(),
                UUID.randomUUID(),
                e.prevHash(),
                e.hash(),
                e.type(),
                e.occurredAt(),
                e.actorType(),
                e.actorId(),
                e.onBehalfOf(),
                e.payload()));
      }
      moved.forEach(e -> events(a).put(e.seq(), e));
    });
    attacks.add(a -> replace(a, 2, c -> withPrev(c, "cd".repeat(32))));
    attacks.add(a -> replace(a, 2, c -> withHash(c, "ef".repeat(32))));
    attacks.add(a -> a.trail.leaves(ENV).removeIf(l -> l.checkpointId() == 1 && l.index() == 1));
    attacks.add(a -> replace(a, 1, c -> withRoot(c, "aa".repeat(32))));
    attacks.add(a -> {
      Leaf leaf = a.leafOf(ENV, 1, target);
      a.replaceLeaf(
          ENV,
          leaf,
          new Leaf(1, leaf.index(), leaf.scope(), leaf.seq(), leaf.headHash(), List.of()));
    });
    attacks.add(a ->
        replace(
            a,
            2,
            c ->
                withToken(
                    c, canaries.get("token").getBytes(StandardCharsets.UTF_8), c.tsaGenTime())));
    attacks.add(a ->
        replace(
            a,
            2,
            c -> {
              byte[] token = a.stamps.stamp("bb".repeat(32), c.createdAt());
              return withToken(c, token, TestStamps.genTimeOf(token));
            }));
    attacks.add(a -> replace(a, 2, c -> withToken(c, c.tsaToken(), c.tsaGenTime().plusSeconds(1))));
    attacks.add(a -> {
      a.clock.advance(Duration.ofMinutes(-40));
      a.checkpoint(ENV);
    });
    attacks.add(a -> {
      List<Event> edited = a.eventsOf(ENV, target);
      edited.set(1, MemoryAnchor.withPayload(edited.get(1), payload()));
      a.rewrite(ENV, target, edited);
    });
    attacks.add(a -> {
      a.trail.events(ENV, other).clear();
      a.trail.heads(ENV).remove(other);
    });
    attacks.add(a -> {
      a.appendMany("sandbox", target, 2);
      Head sandbox = a.trail.heads("sandbox").get(target);
      a.clock.advance(Duration.ofMinutes(5));
      a.checkpoint(ENV, List.of(new AnchorLeaf(target, 2, sandbox.lastHash())));
    });
    attacks.add(a -> {
      a.clock.advance(Duration.ofHours(3));
      a.checkpoint(ENV);
      AuditScope late = AuditScope.envelope(UUID.randomUUID());
      a.clock.advance(Duration.ofHours(-2));
      a.append(ENV, late, Map.of("email", canaries.get("email")));
      a.clock.advance(Duration.ofHours(2).plusMinutes(50));
      a.checkpoint(ENV);
    });

    for (Consumer<MemoryAnchor> attack : attacks) {
      fixture();
      attack.accept(anchor);
      VerificationReport report = anchor.verify(ENV);
      if (!report.passed()) {
        failedReports++;
      }
      reports.add(report.toJson());
      reports.add(report.toString());
      ChainResult chain =
          new ChainVerifier(anchor.trail, VerifierOptions.defaults(), anchor.clock)
              .verify(ENV, target);
      reports.add(chain.toString());
    }
    // Escopo de conta: o id do escopo é o id da conta, que vai ao relatório e não ao log
    MemoryAnchor accountAnchor = new MemoryAnchor();
    AuditScope accountScope = AuditScope.account(accountAnchor.account);
    accountScopeId = accountAnchor.account.toString();
    accountAnchor.append(ENV, accountScope, Map.of("email", canaries.get("email")));
    accountAnchor.append(ENV, accountScope, Map.of("n", 2L));
    accountAnchor.checkpoint(ENV);
    java.util.TreeMap<Long, Event> accountEvents = accountAnchor.trail.events(ENV, accountScope);
    accountEvents.put(2L, MemoryAnchor.withPayload(accountEvents.get(2L), payload()));
    VerificationReport accountReport = accountAnchor.verify(ENV);
    if (!accountReport.passed()) {
      failedReports++;
    }
    accountScopeReport = accountReport.toJson();
    new ChainVerifier(accountAnchor.trail, VerifierOptions.defaults(), accountAnchor.clock)
        .verify(ENV, accountScope);
    tenantIds.add(accountAnchor.organization.toString());

    try {
      AuditVerifier.requireEnvironment(canaries.get("type"));
    } catch (AuditVerificationException e) {
      exceptionTexts.add(e.toString());
    }
  }

  private String payload() {
    return "{\"email\":\""
        + canaries.get("email")
        + "x\",\"name\":\""
        + canaries.get("name")
        + "\"}";
  }

  private java.util.TreeMap<Long, Event> events(MemoryAnchor a) {
    return a.trail.events(ENV, target);
  }

  private static void replace(
      MemoryAnchor a, long id, java.util.function.UnaryOperator<Checkpoint> change) {
    a.replace(ENV, change.apply(a.trail.checkpoints(ENV).get(id)));
  }

  private static Checkpoint withPrev(Checkpoint c, String prev) {
    return new Checkpoint(
        c.id(),
        c.createdAt(),
        c.leafCount(),
        c.merkleRoot(),
        prev,
        c.checkpointHash(),
        c.tsaToken(),
        c.tsaGenTime());
  }

  private static Checkpoint withHash(Checkpoint c, String hash) {
    return new Checkpoint(
        c.id(),
        c.createdAt(),
        c.leafCount(),
        c.merkleRoot(),
        c.prevCheckpointHash(),
        hash,
        c.tsaToken(),
        c.tsaGenTime());
  }

  private static Checkpoint withRoot(Checkpoint c, String root) {
    return new Checkpoint(
        c.id(),
        c.createdAt(),
        c.leafCount(),
        root,
        c.prevCheckpointHash(),
        c.checkpointHash(),
        c.tsaToken(),
        c.tsaGenTime());
  }

  private static Checkpoint withToken(Checkpoint c, byte[] token, java.time.Instant genTime) {
    return new Checkpoint(
        c.id(),
        c.createdAt(),
        c.leafCount(),
        c.merkleRoot(),
        c.prevCheckpointHash(),
        c.checkpointHash(),
        token,
        genTime);
  }
}
