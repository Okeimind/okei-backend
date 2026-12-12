package io.github.okeimind.spikes.s2.anchor;

import static io.github.okeimind.spikes.s2.TestEvents.newEnvelopeScope;
import static io.github.okeimind.spikes.s2.TestEvents.newTenant;
import static io.github.okeimind.spikes.s2.TestEvents.signedData;

import io.github.okeimind.spikes.s2.AnchorPki;
import io.github.okeimind.spikes.s2.DatabaseAttacker;
import io.github.okeimind.spikes.s2.SimulatedClock;
import io.github.okeimind.spikes.s2.TrailDatabase;
import io.github.okeimind.spikes.s2.trail.AuditEvent;
import io.github.okeimind.spikes.s2.trail.AuditTrail;
import io.github.okeimind.spikes.s2.trail.TenantRef;
import io.github.okeimind.spikes.s2.verify.TrailVerifier;
import io.github.okeimind.spikes.s2.verify.VerificationReport;
import io.github.okeimind.spikes.s2.worm.WormStore;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Montagem dos testes da âncora: banco novo (os checkpoints não têm tenant), trilha, WORM própria
 * em {@code target/s2-worm/}, checkpointer, verificadores e o atacante com escrita no banco.
 */
final class AnchorFixture {

  /** Ambiente fixo de teste na chave da WORM. */
  static final String ENVIRONMENT = "test";

  final SimulatedClock clock;
  final AnchorPki tsa;
  final TrailDatabase db;
  final AuditTrail trail;
  final WormStore wormStore;
  final CheckpointWorm worm;
  final Checkpointer checkpointer;
  final TrailVerifier verifier;
  final TrailVerifier verifierWithoutAnchorComparison;
  final DatabaseAttacker attacker;
  private final Map<String, TenantRef> tenants = new LinkedHashMap<>();

  AnchorFixture(SimulatedClock clock, AnchorPki tsa) {
    this.clock = clock;
    this.tsa = tsa;
    this.db = TrailDatabase.shared().newDatabase();
    this.trail = new AuditTrail(clock);
    this.wormStore = new WormStore(newWormDirectory());
    this.worm = new CheckpointWorm(wormStore, ENVIRONMENT);
    this.checkpointer = new Checkpointer(tsa.stamper(), clock, worm);
    this.verifier = new TrailVerifier(tsa.validator(clock), TrailVerifier.Options.defaults());
    this.verifierWithoutAnchorComparison =
        new TrailVerifier(
            tsa.validator(clock),
            new TrailVerifier.Options(false, TrailVerifier.Options.defaults().maxStampDelay()));
    this.attacker = new DatabaseAttacker(db);
  }

  static Path newWormDirectory() {
    return Path.of(System.getProperty("okei.spike.output", "target/s2-output"))
        .resolveSibling("s2-worm")
        .resolve(UUID.randomUUID().toString());
  }

  String newScopeWithEvents(int count) throws SQLException {
    TenantRef tenant = newTenant();
    String scope = newEnvelopeScope();
    tenants.put(scope, tenant);
    try (Connection connection = db.apiTransaction(tenant)) {
      trail.openScope(connection, tenant, scope);
      connection.commit();
    }
    append(scope, count);
    return scope;
  }

  void append(String scope, int count) throws SQLException {
    TenantRef tenant = tenants.get(scope);
    for (int i = 0; i < count; i++) {
      clock.advance(Duration.ofSeconds(1));
      try (Connection connection = db.apiTransaction(tenant)) {
        trail.append(connection, tenant, scope, "signer.signed", signedData(i));
        connection.commit();
      }
    }
  }

  /**
   * Reescrita consistente do escopo, pelo administrador do banco, com o conteúdo do evento {@code
   * seq} alterado: todos os hashes a partir dele mudam, e a cabeça também.
   */
  void alterEventConsistently(String scope, long seq) throws SQLException {
    attacker.rewriteConsistently(
        scope,
        events -> {
          AuditEvent target = events.get((int) seq - 1);
          Map<String, @Nullable Object> data = new LinkedHashMap<>(target.data());
          data.put("geo", "altered");
          events.set(
              (int) seq - 1,
              AuditEvent.create(
                  target.scope(),
                  target.seq(),
                  target.prevHash(),
                  target.type(),
                  target.occurredAt(),
                  data));
          return events;
        });
  }

  /** Uma rodada do checkpointer dado, 30 segundos depois. */
  Checkpointer.Run run(Checkpointer with) throws SQLException {
    clock.advance(Duration.ofSeconds(30));
    try (Connection worker = db.connectAs("app_worker")) {
      return with.run(worker);
    }
  }

  Checkpointer.Run run() throws SQLException {
    return run(checkpointer);
  }

  /** Uma rodada que precisa gravar um checkpoint ou não gravar nada; divergência falha o teste. */
  Optional<Checkpoint> checkpoint() throws SQLException {
    Checkpointer.Run run = run();
    if (run.outcome() == Checkpointer.Outcome.DIVERGENCE) {
      throw new AssertionError("unexpected divergence: " + run.divergence());
    }
    return Optional.ofNullable(run.written());
  }

  Map<String, List<AuditEvent>> events(String... scopes) throws SQLException {
    Map<String, List<AuditEvent>> events = new LinkedHashMap<>();
    for (String scope : scopes) {
      try (Connection connection = db.apiTransaction(tenants.get(scope))) {
        events.put(scope, AuditTrail.readScope(connection, scope));
        connection.rollback();
      }
    }
    return events;
  }

  List<Checkpoint> checkpoints() throws SQLException {
    try (Connection worker = db.connectAs("app_worker")) {
      return CheckpointStore.readAll(worker);
    }
  }

  /** Verificação completa, a partir da WORM. */
  VerificationReport verifyFull(String... scopes) throws SQLException {
    return verifier.verifyAgainstWorm(events(scopes), checkpoints(), worm);
  }

  /** Verificação só com o banco. */
  VerificationReport verify(TrailVerifier with, String... scopes) throws SQLException {
    return with.verify(events(scopes), checkpoints());
  }
}
