package io.github.okeimind.spikes.s2.anchor;

import static io.github.okeimind.spikes.s2.TestEvents.newEnvelopeScope;
import static io.github.okeimind.spikes.s2.TestEvents.newTenant;
import static io.github.okeimind.spikes.s2.TestEvents.signedData;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.spikes.s2.AnchorPki;
import io.github.okeimind.spikes.s2.DatabaseAttacker;
import io.github.okeimind.spikes.s2.SimulatedClock;
import io.github.okeimind.spikes.s2.TrailDatabase;
import io.github.okeimind.spikes.s2.trail.AuditEvent;
import io.github.okeimind.spikes.s2.trail.AuditTrail;
import io.github.okeimind.spikes.s2.trail.TenantRef;
import io.github.okeimind.spikes.s2.verify.EventStatus;
import io.github.okeimind.spikes.s2.verify.Issue;
import io.github.okeimind.spikes.s2.verify.Issue.Kind;
import io.github.okeimind.spikes.s2.verify.RootTimestampValidator.TimestampCheck;
import io.github.okeimind.spikes.s2.verify.ScopeReport;
import io.github.okeimind.spikes.s2.verify.TrailVerifier;
import io.github.okeimind.spikes.s2.verify.VerificationReport;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.stream.LongStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Checkpoint Merkle carimbado pela TSA local e verificação contra a âncora, com os ataques de quem
 * tem escrita no banco. Cada teste usa um banco próprio, porque os checkpoints não têm tenant.
 */
class AnchorIT {

  private static final Instant START = Instant.parse("2026-12-07T12:00:00Z");
  private static final int EVENTS = 8;
  private static final long TARGET = 4;

  private static SimulatedClock clock;
  private static AnchorPki tsa;
  private static AnchorPki otherTsa;

  private TrailDatabase db;
  private AuditTrail trail;
  private Checkpointer checkpointer;
  private TrailVerifier verifier;
  private TrailVerifier verifierWithoutAnchorComparison;
  private DatabaseAttacker attacker;
  private final Map<String, TenantRef> tenants = new LinkedHashMap<>();

  @BeforeAll
  static void startTsas() throws Exception {
    clock = new SimulatedClock(START);
    tsa = AnchorPki.start(clock);
    // TSA de outra AC, fora do TrustStore da verificação
    otherTsa = AnchorPki.start(clock);
  }

  @AfterAll
  static void stopTsas() {
    tsa.close();
    otherTsa.close();
  }

  @BeforeEach
  void setUp() {
    clock.set(START);
    db = TrailDatabase.shared().newDatabase();
    trail = new AuditTrail(clock);
    checkpointer = new Checkpointer(tsa.stamper(), clock);
    verifier = new TrailVerifier(tsa.validator(clock), TrailVerifier.Options.defaults());
    verifierWithoutAnchorComparison =
        new TrailVerifier(
            tsa.validator(clock),
            new TrailVerifier.Options(false, TrailVerifier.Options.defaults().maxStampDelay()));
    attacker = new DatabaseAttacker(db);
  }

  // Apoio

  private String newScopeWithEvents(int count) throws SQLException {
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

  private void append(String scope, int count) throws SQLException {
    TenantRef tenant = tenants.get(scope);
    for (int i = 0; i < count; i++) {
      clock.advance(Duration.ofSeconds(1));
      try (Connection connection = db.apiTransaction(tenant)) {
        trail.append(connection, tenant, scope, "signer.signed", signedData(i));
        connection.commit();
      }
    }
  }

  private Optional<Checkpoint> checkpoint() throws SQLException {
    clock.advance(Duration.ofSeconds(30));
    try (Connection worker = db.connectAs("app_worker")) {
      return checkpointer.run(worker);
    }
  }

  private VerificationReport verify(TrailVerifier with, String... scopes) throws SQLException {
    Map<String, List<AuditEvent>> events = new LinkedHashMap<>();
    for (String scope : scopes) {
      try (Connection connection = db.apiTransaction(tenants.get(scope))) {
        events.put(scope, AuditTrail.readScope(connection, scope));
        connection.rollback();
      }
    }
    List<Checkpoint> checkpoints;
    try (Connection worker = db.connectAs("app_worker")) {
      checkpoints = CheckpointStore.readAll(worker);
    }
    return with.verify(events, checkpoints);
  }

  private static List<EventStatus> statuses(ScopeReport report, long upTo) {
    return LongStream.rangeClosed(1, upTo).mapToObj(report::statusOf).toList();
  }

  private static List<EventStatus> repeat(EventStatus status, long times) {
    return Collections.nCopies((int) times, status);
  }

  private static List<Kind> kinds(List<Issue> issues) {
    return issues.stream().map(Issue::kind).distinct().toList();
  }

  // Checkpoint e verificação

  @Test
  void checkpointStampsTheAdvancedHeadsAndAnIntactTrailVerifies() throws Exception {
    String first = newScopeWithEvents(5);
    String second = newScopeWithEvents(3);

    Checkpoint checkpoint = checkpoint().orElseThrow();

    assertThat(checkpoint.id()).isEqualTo(1);
    assertThat(checkpoint.leaves())
        .extracting(l -> l.leaf().scope(), l -> l.leaf().seq())
        .containsExactlyInAnyOrder(
            org.assertj.core.groups.Tuple.tuple(first, 5L),
            org.assertj.core.groups.Tuple.tuple(second, 3L));
    assertThat(checkpoint.createdAt()).isEqualTo(clock.instant());
    assertThat(checkpoint.tsaGenTime()).isEqualTo(clock.instant());
    assertThat(tsa.validator(clock).check(checkpoint.tsaToken(), checkpoint.rootBytes()).valid())
        .isTrue();
    // Controle: o mesmo carimbo não vale para outra raiz
    assertThat(tsa.validator(clock).check(checkpoint.tsaToken(), new byte[32]).valid()).isFalse();

    VerificationReport report = verify(verifier, first, second);
    assertThat(report.passed()).isTrue();
    assertThat(statuses(report.scope(first), 5)).isEqualTo(repeat(EventStatus.VERIFIED, 5));
    assertThat(report.scope(first).anchoredSeq()).isEqualTo(5);
    assertThat(report.scope(second).anchoredSeq()).isEqualTo(3);

    // Nenhuma cabeça avançou: não há checkpoint novo
    assertThat(checkpoint()).isEmpty();

    writeEvidenceForAnExternalCheck(checkpoint);
  }

  /**
   * Grava a raiz, o carimbo e os certificados públicos da AC de teste em {@code target/s2-output},
   * para conferir o carimbo com uma ferramenta comum ({@code openssl ts -verify}).
   */
  private static void writeEvidenceForAnExternalCheck(Checkpoint checkpoint) throws Exception {
    Path dir = Path.of(System.getProperty("okei.spike.output", "target/s2-output"));
    Files.createDirectories(dir);
    Files.write(dir.resolve("checkpoint-root.bin"), checkpoint.rootBytes());
    Files.write(dir.resolve("checkpoint-token.der"), checkpoint.tsaToken());
    Files.writeString(dir.resolve("ca-root.pem"), pem(tsa.pki.root().certificate()));
    Files.writeString(
        dir.resolve("ca-intermediate.pem"), pem(tsa.pki.intermediate().certificate()));
  }

  private static String pem(X509Certificate certificate) throws Exception {
    return "-----BEGIN CERTIFICATE-----\n"
        + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
            .encodeToString(certificate.getEncoded())
        + "\n-----END CERTIFICATE-----\n";
  }

  @Test
  void timestampValidatorAcceptsOnlyTheTrustedTsaOverTheSameRoot() {
    byte[] root = Merkle.leafHash(new byte[] {7});
    byte[] trusted = tsa.stamper().stamp(root);
    byte[] untrusted = otherTsa.stamper().stamp(root);

    assertThat(tsa.validator(clock).check(trusted, root))
        .isEqualTo(new TimestampCheck(true, START, "ok"));
    assertThat(tsa.validator(clock).check(untrusted, root))
        .isEqualTo(new TimestampCheck(false, START, "INDETERMINATE/NO_CERTIFICATE_CHAIN_FOUND"));
    assertThat(tsa.validator(clock).check(trusted, Merkle.leafHash(new byte[] {8})).detail())
        .isEqualTo("message imprint does not match the root");
    assertThat(tsa.validator(clock).check(new byte[] {1, 2, 3}, root).valid()).isFalse();
  }

  @Test
  void checkpointRunsWithoutTenantContextThroughTheBootstrapFunctionOnly() throws Exception {
    newScopeWithEvents(2);

    try (Connection worker = db.connectAs("app_worker")) {
      worker.setAutoCommit(false);
      assertThat(count(worker, "SELECT count(*) FROM audit_event")).isZero();
      assertThat(count(worker, "SELECT count(*) FROM audit_chain")).isZero();
      assertThat(count(worker, "SELECT count(*) FROM list_advanced_heads()")).isEqualTo(1);
      worker.rollback();
    }
    try (Connection api = db.connectAs("app_api")) {
      assertThatThrownBy(() -> count(api, "SELECT count(*) FROM list_advanced_heads()"))
          .isInstanceOf(SQLException.class)
          .extracting(e -> ((SQLException) e).getSQLState())
          .isEqualTo("42501");
    }
  }

  private static int count(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getInt(1);
    }
  }

  @Test
  void eventsAfterTheLastCheckpointAreUnanchoredUntilTheNextCheckpoint() throws Exception {
    String scope = newScopeWithEvents(4);
    checkpoint().orElseThrow();
    append(scope, 3);

    ScopeReport before = verify(verifier, scope).scope(scope);
    assertThat(before.passed()).isTrue();
    assertThat(before.anchoredSeq()).isEqualTo(4);
    assertThat(statuses(before, 7))
        .containsExactly(
            EventStatus.VERIFIED,
            EventStatus.VERIFIED,
            EventStatus.VERIFIED,
            EventStatus.VERIFIED,
            EventStatus.UNANCHORED,
            EventStatus.UNANCHORED,
            EventStatus.UNANCHORED);

    Checkpoint next = checkpoint().orElseThrow();
    assertThat(next.leaves()).extracting(l -> l.leaf().seq()).containsExactly(7L);

    ScopeReport after = verify(verifier, scope).scope(scope);
    assertThat(after.passed()).isTrue();
    assertThat(statuses(after, 7)).isEqualTo(repeat(EventStatus.VERIFIED, 7));
  }

  // Ataques sem recálculo: a própria cadeia aponta o primeiro registro inválido

  enum Attack {
    DELETE,
    ALTER,
    INSERT,
    REORDER
  }

  private AuditEvent forgedEvent(String scope, long seq, @Nullable String prevHash) {
    return AuditEvent.create(
        scope, seq, prevHash, "signer.signed", clock.instant(), signedData(999));
  }

  @ParameterizedTest
  @EnumSource(Attack.class)
  void naiveTamperingIsPointedAtByTheChainItself(Attack attack) throws Exception {
    String scope = newScopeWithEvents(EVENTS);
    checkpoint().orElseThrow();
    List<AuditEvent> original = attacker.read(scope);

    long expectedFirstInvalid =
        switch (attack) {
          case DELETE -> {
            attacker.deleteEvent(scope, TARGET);
            yield TARGET;
          }
          case ALTER -> {
            attacker.alterData(scope, TARGET);
            yield TARGET;
          }
          case INSERT -> {
            // O evento forjado aponta certo para o anterior; quem quebra é o seguinte
            AuditEvent previous = original.get((int) TARGET - 2);
            attacker.insertEvent(scope, TARGET, forgedEvent(scope, TARGET, previous.hash()));
            yield TARGET + 1;
          }
          case REORDER -> {
            attacker.swapEvents(scope, TARGET, TARGET + 1);
            yield TARGET;
          }
        };

    ScopeReport report = verify(verifier, scope).scope(scope);
    assertThat(report.passed()).isFalse();
    assertThat(report.firstInvalidSeq()).isEqualTo(expectedFirstInvalid);
    assertThat(report.issues()).anyMatch(i -> i.kind().isChain());
    assertThat(report.statusOf(expectedFirstInvalid)).isEqualTo(EventStatus.FAILED);

    // Sem a comparação com a âncora, a cadeia sozinha ainda reprova
    ScopeReport chainOnly = verify(verifierWithoutAnchorComparison, scope).scope(scope);
    assertThat(chainOnly.passed()).isFalse();
    assertThat(chainOnly.firstInvalidSeq()).isEqualTo(expectedFirstInvalid);
  }

  // Reescrita completa e consistente: só a âncora pega

  private static UnaryOperator<List<AuditEvent>> edit(Attack attack, AuditEvent forged) {
    int index = (int) TARGET - 1;
    return events -> {
      switch (attack) {
        case DELETE -> events.remove(index);
        case ALTER -> {
          AuditEvent target = events.get(index);
          Map<String, @Nullable Object> data = new LinkedHashMap<>(target.data());
          data.put("geo", "altered");
          events.set(
              index,
              AuditEvent.create(
                  target.scope(),
                  target.seq(),
                  target.prevHash(),
                  target.type(),
                  target.occurredAt(),
                  data));
        }
        case INSERT -> events.add(index, forged);
        case REORDER -> Collections.swap(events, index, index + 1);
      }
      return events;
    };
  }

  @ParameterizedTest
  @EnumSource(Attack.class)
  void consistentRewriteOfTheWholeChainIsCaughtOnlyByTheStampedCheckpoint(Attack attack)
      throws Exception {
    String scope = newScopeWithEvents(EVENTS);
    String untouched = newScopeWithEvents(3);
    checkpoint().orElseThrow();

    // Controle: a cadeia intacta passa
    assertThat(verify(verifier, scope, untouched).passed()).isTrue();

    attacker.rewriteConsistently(scope, edit(attack, forgedEvent(scope, 1, null)));

    VerificationReport report = verify(verifier, scope, untouched);
    ScopeReport rewritten = report.scope(scope);
    // A cadeia reescrita é consistente: nenhum problema de cadeia
    assertThat(rewritten.issues()).noneMatch(i -> i.kind().isChain());
    assertThat(kinds(rewritten.issues()))
        .containsExactly(
            attack == Attack.DELETE ? Kind.ANCHORED_EVENT_MISSING : Kind.ANCHORED_HEAD_MISMATCH);
    assertThat(rewritten.issues()).extracting(Issue::seq).containsOnly((long) EVENTS);
    assertThat(statuses(rewritten, EVENTS - 1)).containsOnly(EventStatus.FAILED);
    assertThat(report.checkpointIssues()).isEmpty();
    assertThat(report.scope(untouched).passed()).isTrue();

    // Controle negativo: sem a comparação com a âncora, a reescrita passaria
    VerificationReport withoutAnchor = verify(verifierWithoutAnchorComparison, scope, untouched);
    assertThat(withoutAnchor.passed()).isTrue();
    assertThat(withoutAnchor.scope(scope).statusOf(1)).isEqualTo(EventStatus.VERIFIED);
  }

  // Falsificação do checkpoint depois da reescrita

  enum Forgery {
    LEAF_ONLY,
    LEAVES_AND_ROOT,
    STAMP_FROM_ANOTHER_TSA,
    LATER_STAMP_FROM_THE_SAME_TSA
  }

  @ParameterizedTest
  @EnumSource(Forgery.class)
  void forgingTheCheckpointForTheRewrittenChainIsCaught(Forgery forgery) throws Exception {
    String scope = newScopeWithEvents(EVENTS);
    newScopeWithEvents(3);
    Checkpoint original = checkpoint().orElseThrow();
    List<AuditEvent> rewritten =
        attacker.rewriteConsistently(scope, edit(Attack.ALTER, forgedEvent(scope, 1, null)));
    String newHead = rewritten.getLast().hash();

    Kind expected =
        switch (forgery) {
          case LEAF_ONLY -> {
            attacker.forgeLeafHead(original.id(), scope, newHead);
            yield Kind.ROOT_MISMATCH;
          }
          case LEAVES_AND_ROOT -> {
            attacker.forgeCheckpoint(original.id(), scope, newHead, null, null);
            yield Kind.TIMESTAMP_INVALID;
          }
          case STAMP_FROM_ANOTHER_TSA -> {
            attacker.forgeCheckpoint(original.id(), scope, newHead, otherTsa.stamper(), null);
            yield Kind.TIMESTAMP_INVALID;
          }
          case LATER_STAMP_FROM_THE_SAME_TSA -> {
            clock.advance(Duration.ofDays(3));
            attacker.forgeCheckpoint(original.id(), scope, newHead, tsa.stamper(), null);
            yield Kind.STAMP_TIME_MISMATCH;
          }
        };

    VerificationReport report = verify(verifier, scope);
    assertThat(report.passed()).isFalse();
    assertThat(kinds(report.checkpointIssues())).containsExactly(expected);
    assertThat(report.scope(scope).statusOf(1)).isEqualTo(EventStatus.FAILED);
    if (forgery != Forgery.LEAF_ONLY) {
      // Raiz e provas foram refeitas de forma consistente: só o carimbo denuncia
      assertThat(report.scope(scope).issues())
          .noneMatch(i -> i.kind() == Kind.INCLUSION_PROOF_INVALID)
          .noneMatch(i -> i.kind() == Kind.ANCHORED_HEAD_MISMATCH);
    }
  }

  /**
   * Limite medido: quem tem escrita no banco e acesso à mesma TSA pode refazer o checkpoint com um
   * carimbo novo e trocar também o instante do checkpoint. Sem uma cópia do checkpoint fora do
   * banco, a verificação não tem como notar.
   */
  @Test
  void restampWithForgedCheckpointTimeIsNotCaughtFromTheDatabaseAlone() throws Exception {
    String scope = newScopeWithEvents(EVENTS);
    Checkpoint original = checkpoint().orElseThrow();
    List<AuditEvent> rewritten =
        attacker.rewriteConsistently(scope, edit(Attack.ALTER, forgedEvent(scope, 1, null)));

    clock.advance(Duration.ofDays(3));
    attacker.forgeCheckpoint(
        original.id(), scope, rewritten.getLast().hash(), tsa.stamper(), clock.instant());

    VerificationReport report = verify(verifier, scope);
    assertThat(report.passed()).isTrue();
    // A raiz original, guardada fora do banco, denunciaria a troca
    try (Connection worker = db.connectAs("app_worker")) {
      Checkpoint forged = CheckpointStore.readAll(worker).getFirst();
      assertThat(forged.merkleRoot()).isNotEqualTo(original.merkleRoot());
    }
  }

  @Test
  void deletedCheckpointInTheMiddleIsCaughtAndTheLastOneLeavesEventsUnanchored() throws Exception {
    String scope = newScopeWithEvents(2);
    checkpoint().orElseThrow();
    append(scope, 2);
    checkpoint().orElseThrow();
    append(scope, 2);
    checkpoint().orElseThrow();
    assertThat(verify(verifier, scope).passed()).isTrue();

    attacker.deleteCheckpoint(2);
    VerificationReport withoutMiddle = verify(verifier, scope);
    assertThat(withoutMiddle.passed()).isFalse();
    assertThat(withoutMiddle.checkpointIssues())
        .containsExactly(new Issue(Kind.CHECKPOINT_MISSING, null, 0, 2));

    // Limite medido: sem o último checkpoint, os eventos dele voltam a ficar sem âncora
    attacker.deleteCheckpoint(3);
    ScopeReport withoutLast = verify(verifier, scope).scope(scope);
    assertThat(withoutLast.passed()).isTrue();
    assertThat(statuses(withoutLast, 6))
        .containsExactly(
            EventStatus.VERIFIED,
            EventStatus.VERIFIED,
            EventStatus.UNANCHORED,
            EventStatus.UNANCHORED,
            EventStatus.UNANCHORED,
            EventStatus.UNANCHORED);
  }
}
