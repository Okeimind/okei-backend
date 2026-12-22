package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static io.github.okeimind.audit.anchor.AnchorRig.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.ActorType;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.anchor.Checkpointer.Outcome;
import io.github.okeimind.audit.anchor.Checkpointer.Round;
import io.github.okeimind.audit.internal.EventHash;
import io.github.okeimind.audit.internal.HashedEvent;
import io.github.okeimind.audit.verify.AnchorLeaf;
import io.github.okeimind.audit.verify.CheckpointHeader;
import io.github.okeimind.audit.verify.Merkle;
import io.github.okeimind.audit.verify.VerificationReport;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.shared.Jcs;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.tsp.TimeStampToken;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O checkpoint encadeado de ponta a ponta, com o banco real, o {@code append} real nos dois
 * ambientes, a {@code TimestampPort} real contra a TSA do {@code okei-devtools} de cada ambiente e
 * a WORM local: cabeçalho, {@code checkpoint_hash}, carimbo sobre ele, provas de inclusão, objeto
 * da WORM igual à linha, ids contíguos por ambiente e o verificador da cadeia passando.
 */
@Testcontainers
class AnchorIT {

  @Container
  private static final PostgreSQLContainer POSTGRES =
      io.github.okeimind.db.MigratedPostgres.newContainer();

  private static AnchorRig rig;

  @BeforeAll
  static void start() throws SQLException {
    rig = AnchorRig.start(POSTGRES);
  }

  @AfterAll
  static void stop() {
    if (rig != null) {
      rig.close();
    }
  }

  @BeforeEach
  void reset() throws SQLException {
    rig.reset();
  }

  @Test
  void checkpointStampsTheChainedHeaderAndTheIntactTrailVerifies() throws Exception {
    AuditScope first = rig.envelopeWithEvents(PRODUCTION, 3);
    AuditScope second = rig.envelopeWithEvents(PRODUCTION, 2);
    AuditScope other = rig.envelopeWithEvents(SANDBOX, 2);
    rig.db.clock.advance(Duration.ofNanos(123_456_789));
    Instant createdAt = rig.db.clock.instant().truncatedTo(ChronoUnit.MICROS);

    Round round = rig.checkpointer().run(PRODUCTION);

    assertThat(round.outcome()).isEqualTo(Outcome.WRITTEN);
    StoredCheckpoint written = round.written();
    CheckpointHeader header = written.header();
    assertThat(header.environment()).isEqualTo(PRODUCTION);
    assertThat(header.id()).isEqualTo(1);
    assertThat(header.prevCheckpointHash()).isNull();
    assertThat(header.createdAt()).isEqualTo(createdAt);
    assertThat(header.leafCount()).isEqualTo(2);
    assertThat(written.leaves())
        .extracting(leaf -> leaf.leaf().scope())
        .containsExactlyInAnyOrder(first, second)
        .doesNotContain(other);

    // checkpoint_hash = SHA-256(JCS(cabeçalho)), com o ambiente no cabeçalho
    byte[] canonical = Jcs.canonicalize(header.toJson());
    assertThat(new String(canonical, java.nio.charset.StandardCharsets.UTF_8))
        .contains("\"environment\":\"production\"");
    assertThat(written.checkpointHash()).isEqualTo(hex(sha256(canonical)));

    // O carimbo é do SHA-256 dos 32 bytes do checkpoint_hash, não da raiz
    TimeStampToken token = new TimeStampToken(new CMSSignedData(written.tsaToken()));
    byte[] imprint = token.getTimeStampInfo().getMessageImprintDigest();
    assertThat(imprint).isEqualTo(sha256(HexFormat.of().parseHex(written.checkpointHash())));
    assertThat(imprint).isNotEqualTo(sha256(HexFormat.of().parseHex(header.merkleRoot())));
    assertThat(token.getTimeStampInfo().getGenTime().toInstant()).isEqualTo(written.tsaGenTime());
    assertThat(Duration.between(createdAt, written.tsaGenTime()).abs())
        .isLessThanOrEqualTo(Duration.ofMinutes(5));
    assertThat(rig.productionTsa.requests()).isEqualTo(1);
    assertThat(rig.sandboxTsa.requests()).isZero();

    // A prova de inclusão de cada cabeça leva à raiz carimbada
    List<byte[]> leafHashes = new ArrayList<>();
    for (StoredCheckpoint.StoredLeaf leaf : written.leaves()) {
      leafHashes.add(leaf.leaf().hash());
    }
    assertThat(hex(Merkle.root(leafHashes))).isEqualTo(header.merkleRoot());
    for (StoredCheckpoint.StoredLeaf leaf : written.leaves()) {
      assertThat(
              Merkle.verifyInclusion(
                  leaf.leaf().hash(),
                  leaf.index(),
                  written.leaves().size(),
                  leaf.proof().stream().map(HexFormat.of()::parseHex).toList(),
                  HexFormat.of().parseHex(header.merkleRoot())))
          .isTrue();
    }

    // A linha do banco é igual ao objeto da WORM, que foi gravado com uma versão só
    StoredCheckpoint row = rig.row(PRODUCTION, 1).orElseThrow();
    assertThat(row).isEqualTo(written);
    assertThat(row.wormKey()).isEqualTo("checkpoints/production/00000000000000000001");
    assertThat(rig.worm.versions(row.wormKey())).containsExactly(row.wormVersionId());
    assertThat(
            CheckpointObject.matches(
                row, row.wormKey(), row.wormVersionId(), rig.wormObject(PRODUCTION, 1)))
        .isTrue();

    VerificationReport report = rig.db.verify(PRODUCTION);
    assertThat(report.passed()).isTrue();
    assertThat(report.totals().checkpoints()).isEqualTo(1);

    writeForOpenssl(written, AnchorTestPki.get().production);
  }

  @Test
  void eachEnvironmentHasItsOwnTsaKeyPrefixIdsAndHash() throws Exception {
    rig.envelopeWithEvents(PRODUCTION, 1);
    rig.envelopeWithEvents(SANDBOX, 1);

    Round sandbox = rig.checkpointer().run(SANDBOX);

    assertThat(sandbox.outcome()).isEqualTo(Outcome.WRITTEN);
    assertThat(sandbox.written().id()).isEqualTo(1);
    assertThat(sandbox.written().wormKey()).isEqualTo("checkpoints/sandbox/00000000000000000001");
    assertThat(rig.sandboxTsa.requests()).isEqualTo(1);
    assertThat(rig.productionTsa.requests()).isZero();
    assertThat(rig.worm.list("checkpoints/production/")).isEmpty();

    // O mesmo cabeçalho com o outro ambiente dá outro checkpoint_hash
    CheckpointHeader header = sandbox.written().header();
    CheckpointHeader moved =
        new CheckpointHeader(
            PRODUCTION,
            header.id(),
            header.createdAt(),
            header.leafCount(),
            header.merkleRoot(),
            header.prevCheckpointHash());
    assertThat(moved.hash()).isNotEqualTo(header.hash());

    Round production = rig.checkpointer().run(PRODUCTION);
    assertThat(production.written().id()).isEqualTo(1);
    assertThat(rig.db.verify(SANDBOX).passed()).isTrue();
    assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
  }

  @Test
  void idsAreContiguousPerEnvironmentAndEachCheckpointChainsOnThePrevious() throws Exception {
    AuditScope scope = rig.envelopeWithEvents(PRODUCTION, 1);
    rig.envelopeWithEvents(SANDBOX, 1);
    Checkpointer checkpointer = rig.checkpointer();
    List<StoredCheckpoint> written = new ArrayList<>();
    written.add(checkpointer.run(PRODUCTION).written());
    assertThat(checkpointer.run(SANDBOX).written().id()).isEqualTo(1);
    rig.append(scope, 2);
    rig.db.clock.advance(Duration.ofMinutes(5));
    written.add(checkpointer.run(PRODUCTION).written());
    rig.db.clock.advance(Duration.ofHours(1));
    Round heartbeat = checkpointer.run(PRODUCTION);
    written.add(heartbeat.written());
    assertThat(heartbeat.written().header().leafCount()).isZero();

    assertThat(rig.ids(PRODUCTION)).containsExactly(1L, 2L, 3L);
    assertThat(rig.ids(SANDBOX)).containsExactly(1L);
    for (int i = 1; i < written.size(); i++) {
      assertThat(written.get(i).header().prevCheckpointHash())
          .isEqualTo(written.get(i - 1).checkpointHash());
    }
    assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
    assertThat(rig.db.verify(SANDBOX).passed()).isTrue();
  }

  /**
   * Checkpoint de 10.000 folhas: grava, o objeto é igual à linha, as provas levam à raiz e a cadeia
   * verifica. Registra o tamanho do objeto e o custo da {@code list_advanced_heads}, sem critério.
   */
  @Test
  void tenThousandLeavesAreWrittenAndVerified() throws Exception {
    int scopes = 10_000;
    insertOrganizationChains(SANDBOX, scopes);

    long start = System.nanoTime();
    int heads;
    try (Connection worker = rig.worker.getConnection();
        Statement statement = worker.createStatement();
        ResultSet row =
            statement.executeQuery("SELECT count(*) FROM public.list_advanced_heads('sandbox')")) {
      row.next();
      heads = row.getInt(1);
    }
    long functionMillis = (System.nanoTime() - start) / 1_000_000;
    assertThat(heads).isEqualTo(scopes);
    List<String> plan = new ArrayList<>();
    try (Connection admin = rig.db.database.admin();
        Statement statement = admin.createStatement();
        ResultSet row =
            statement.executeQuery(
                "EXPLAIN (ANALYZE, BUFFERS) SELECT c.scope_type, c.scope_id, c.last_seq,"
                    + " c.last_hash FROM public.audit_chain c WHERE c.environment = 'sandbox'"
                    + " AND c.last_seq > 0 AND NOT EXISTS (SELECT 1 FROM"
                    + " public.audit_checkpoint_leaf l WHERE l.environment = c.environment AND"
                    + " l.scope_type = c.scope_type AND l.scope_id = c.scope_id AND l.seq ="
                    + " c.last_seq)")) {
      while (row.next()) {
        plan.add(row.getString(1));
      }
    }

    long roundStart = System.nanoTime();
    Round round = rig.checkpointer().run(SANDBOX);
    long roundMillis = (System.nanoTime() - roundStart) / 1_000_000;

    assertThat(round.outcome()).isEqualTo(Outcome.WRITTEN);
    StoredCheckpoint written = round.written();
    assertThat(written.leaves()).hasSize(scopes);
    byte[] object = rig.wormObject(SANDBOX, 1);
    assertThat(
            CheckpointObject.matches(
                rig.row(SANDBOX, 1).orElseThrow(), written.wormKey(), "1", object))
        .isTrue();
    byte[] root = HexFormat.of().parseHex(written.header().merkleRoot());
    for (StoredCheckpoint.StoredLeaf leaf : written.leaves()) {
      assertThat(
              Merkle.verifyInclusion(
                  leaf.leaf().hash(),
                  leaf.index(),
                  scopes,
                  leaf.proof().stream().map(HexFormat.of()::parseHex).toList(),
                  root))
          .isTrue();
    }
    assertThat(rig.db.verify(SANDBOX).passed()).isTrue();

    // Depois do checkpoint, nenhuma cabeça avançou
    long afterStart = System.nanoTime();
    try (Connection worker = rig.worker.getConnection();
        Statement statement = worker.createStatement();
        ResultSet row =
            statement.executeQuery("SELECT count(*) FROM public.list_advanced_heads('sandbox')")) {
      row.next();
      assertThat(row.getInt(1)).isZero();
    }
    long afterMillis = (System.nanoTime() - afterStart) / 1_000_000;

    System.out.printf(
        "anchor 10k: object_bytes=%d round_ms=%d list_advanced_heads_ms=%d (before)"
            + " %d (after, all anchored)%n",
        object.length, roundMillis, functionMillis, afterMillis);
    plan.forEach(line -> System.out.println("anchor 10k plan: " + line));
  }

  /**
   * Cabeças e eventos de {@code count} organizações no escopo da organização, gravados em lote pelo
   * administrador com o hash do {@code append}, para chegar às 10.000 folhas sem 10.000 transações.
   */
  private static void insertOrganizationChains(String environment, int count) throws SQLException {
    Instant at = rig.db.clock.instant().truncatedTo(ChronoUnit.MILLIS);
    List<UUID> organizations = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      organizations.add(UUID.randomUUID());
    }
    rig.db.attack(admin -> {
      try (PreparedStatement org =
              admin.prepareStatement(
                  "INSERT INTO public.organization (id, name, created_at) VALUES (?, 'o', ?)");
          PreparedStatement chain =
              admin.prepareStatement(
                  "INSERT INTO public.audit_chain (environment, scope_type, scope_id,"
                      + " organization_id, last_seq, last_hash)"
                      + " VALUES (?, 'organization', ?, ?, 1, ?)");
          PreparedStatement event =
              admin.prepareStatement(
                  "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
                      + " organization_id, prev_hash, hash, event_type, occurred_at, actor_type,"
                      + " actor_id, payload) VALUES (?, 'organization', ?, 1, ?, NULL, ?,"
                      + " 'organization.updated', ?, 'platform', 'anchor', '{\"n\":1}')")) {
        for (UUID id : organizations) {
          String hash =
              EventHash.of(
                  new HashedEvent(
                      id,
                      null,
                      environment,
                      AuditScope.organization(id),
                      1,
                      null,
                      "organization.updated",
                      at,
                      ActorType.PLATFORM,
                      "anchor",
                      null,
                      Map.of("n", 1L)));
          org.setObject(1, id);
          org.setTimestamp(2, Timestamp.from(at));
          org.addBatch();
          chain.setString(1, environment);
          chain.setObject(2, id);
          chain.setObject(3, id);
          chain.setString(4, hash);
          chain.addBatch();
          event.setString(1, environment);
          event.setObject(2, id);
          event.setObject(3, id);
          event.setString(4, hash);
          event.setTimestamp(5, Timestamp.from(at));
          event.addBatch();
        }
        org.executeBatch();
        chain.executeBatch();
        event.executeBatch();
      }
      return null;
    });
  }

  /**
   * Grava em {@code target/anchor-openssl/} o carimbo, os 32 bytes do {@code checkpoint_hash} e os
   * certificados públicos da raiz e da intermediária, para a conferência com {@code openssl ts
   * -verify}.
   */
  private static void writeForOpenssl(StoredCheckpoint checkpoint, TestPki pki) throws Exception {
    Path directory = Path.of("target", "anchor-openssl");
    Files.createDirectories(directory);
    Files.write(directory.resolve("checkpoint-token.der"), checkpoint.tsaToken());
    Files.write(
        directory.resolve("checkpoint-hash.bin"),
        HexFormat.of().parseHex(checkpoint.checkpointHash()));
    Files.write(
        directory.resolve("other.bin"), HexFormat.of().parseHex(checkpoint.header().merkleRoot()));
    Files.writeString(
        directory.resolve("ca-root.pem"), AnchorTestPki.pem(pki.root().certificate()));
    Files.writeString(
        directory.resolve("ca-intermediate.pem"),
        AnchorTestPki.pem(pki.intermediate().certificate()));
  }

  static byte[] sha256(byte[] data) throws Exception {
    return MessageDigest.getInstance("SHA-256").digest(data);
  }

  static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  static List<AnchorLeaf> leaves(StoredCheckpoint checkpoint) {
    return checkpoint.leaves().stream().map(StoredCheckpoint.StoredLeaf::leaf).toList();
  }
}
