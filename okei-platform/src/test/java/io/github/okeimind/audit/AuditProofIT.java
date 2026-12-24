package io.github.okeimind.audit;

import static io.github.okeimind.audit.AuditCanaries.sha256;
import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static io.github.okeimind.audit.anchor.AnchorRig.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditCatalog.EventType;
import io.github.okeimind.audit.AuditFixtures.StoredEvent;
import io.github.okeimind.audit.AuditFixtures.Tenant;
import io.github.okeimind.audit.anchor.AnchorRig;
import io.github.okeimind.audit.anchor.Checkpointer;
import io.github.okeimind.audit.anchor.HaltReason;
import io.github.okeimind.audit.anchor.StoredCheckpoint;
import io.github.okeimind.audit.internal.KeyDestroyedEventHook;
import io.github.okeimind.audit.verify.AnchorGap;
import io.github.okeimind.audit.verify.CheckpointFinding;
import io.github.okeimind.audit.verify.CheckpointHeader;
import io.github.okeimind.audit.verify.EventStatus;
import io.github.okeimind.audit.verify.Finding;
import io.github.okeimind.audit.verify.Reason;
import io.github.okeimind.audit.verify.TrailSource;
import io.github.okeimind.audit.verify.TrailSource.Event;
import io.github.okeimind.audit.verify.VerificationReport;
import io.github.okeimind.audit.verify.VerificationReport.Limitation;
import io.github.okeimind.audit.verify.VerifyDatabase;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.privacy.DestructionActor;
import io.github.okeimind.privacy.DestructionFixture;
import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.KmsPort;
import io.github.okeimind.privacy.TestMasterKeys;
import io.github.okeimind.privacy.crypto.SignerKeyUnavailableException;
import io.github.okeimind.privacy.crypto.TrailAttacker;
import io.github.okeimind.privacy.crypto.TrailHmac;
import io.github.okeimind.shared.Jcs;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import io.github.okeimind.tenancy.TenantScope;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.BeforeParameterizedClassInvocation;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Suíte de prova da trilha: ataca a cadeia, a âncora e as chaves pelos caminhos reais e confere o
 * motivo exato de cada reprovação. O {@code append} roda como {@code app_api} com RLS, o job da
 * âncora como {@code app_worker}, o carimbo vem da TSA do {@code okei-devtools} e a WORM é a local.
 * O atacante é o administrador do banco: ignora a RLS, desliga os gatilhos e usa a mesma TSA, mas
 * nunca chama a WORM.
 *
 * <p>Ficam aqui só os casos que atravessam módulos e que nenhum outro teste cobre. Os três grupos
 * rodam com o relógio em segundo inteiro, em {@code .500} e em microssegundos: em todos o instante
 * entra no hash dos eventos, no do checkpoint e no carimbo.
 */
@Testcontainers
class AuditProofIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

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

  /**
   * Oito eventos em dois envelopes, ancorados pelo job em três checkpoints: o 1 cobre os quatro
   * primeiros eventos de {@code a}, o 2 os dois de {@code b}, e só o 3 cobre os eventos 5 e 6 de
   * {@code a}. Cada teste parte da trilha íntegra, que passa nos dois modos.
   */
  @Nested
  @ParameterizedClass(name = "relógio em {0}")
  @ValueSource(
      strings = {"2026-12-19T10:00:00Z", "2026-12-19T10:00:00.500Z", "2026-12-19T10:00:00.123456Z"})
  class RewrittenTrailAgainstTheWorm {

    @Parameter String start;

    private AuditScope a;
    private AuditScope b;

    @BeforeEach
    void eightEventsInThreeCheckpoints() throws SQLException {
      rig.reset();
      rig.db.clock.set(Instant.parse(start));
      anchorEightEvents();
    }

    private void anchorEightEvents() throws SQLException {
      a = rig.envelopeWithEvents(PRODUCTION, 4);
      runAndExpect(1);
      b = rig.envelopeWithEvents(PRODUCTION, 2);
      rig.db.clock.advance(Duration.ofMinutes(5));
      runAndExpect(2);
      rig.append(a, 2);
      rig.db.clock.advance(Duration.ofMinutes(5));
      runAndExpect(3);

      VerificationReport full = rig.verifyWithWorm(PRODUCTION);
      VerificationReport databaseOnly = rig.db.verify(PRODUCTION);
      assertThat(full.passed()).as("controle: a trilha íntegra passa contra a WORM").isTrue();
      assertThat(databaseOnly.passed()).as("controle: e passa só com o banco").isTrue();
      assertThat(full.totals().approvedEvents()).isEqualTo(8);
      assertThat(databaseOnly.totals().approvedEvents()).isEqualTo(8);
    }

    private void runAndExpect(long id) {
      assertThat(rig.checkpointer().run(PRODUCTION).written())
          .extracting(StoredCheckpoint::id)
          .isEqualTo(id);
    }

    /**
     * Evento 5 alterado, cadeia recalculada e checkpoint 3 refeito três dias depois com carimbo
     * novo da mesma TSA e o instante trocado pelo {@code genTime} novo.
     */
    @Test
    void lastCheckpointRestampedThreeDaysLaterDiffersFromTheWorm() throws SQLException {
      rewriteEvent(a, 5);
      Instant later = rig.db.clock.instant().plus(Duration.ofDays(3));
      forgeFrom(3, id -> later, id -> later);

      VerificationReport databaseOnly = rig.db.verify(PRODUCTION);
      assertThat(databaseOnly.passed()).isTrue();
      assertThat(databaseOnly.gaps()).hasSize(1);
      assertThat(databaseOnly.notCovered()).contains(Limitation.RESTAMPED_CHECKPOINT);
      assertOnlyTheWormCatches(Map.of(3L, List.of(Reason.CHECKPOINT_DIFFERS_FROM_WORM)));
      assertEventsOfTheAttackedCheckpointFail();
    }

    /**
     * O mesmo ataque quatro minutos depois, com o instante mantido: cabe na tolerância do carimbo e
     * não deixa lacuna, então o modo só com o banco não dá nem sinal.
     */
    @Test
    void lastCheckpointRestampedFourMinutesLaterDiffersFromTheWorm() throws SQLException {
      Instant original = rig.row(PRODUCTION, 3).orElseThrow().header().createdAt();
      rewriteEvent(a, 5);
      forgeFrom(3, id -> original, id -> original.plus(Duration.ofMinutes(4)));

      VerificationReport databaseOnly = rig.db.verify(PRODUCTION);
      assertThat(databaseOnly.passed()).isTrue();
      assertThat(databaseOnly.gaps()).isEmpty();
      assertThat(databaseOnly.notCovered()).contains(Limitation.RESTAMPED_CHECKPOINT);
      assertOnlyTheWormCatches(Map.of(3L, List.of(Reason.CHECKPOINT_DIFFERS_FROM_WORM)));
      assertEventsOfTheAttackedCheckpointFail();
    }

    /**
     * Evento 5 alterado e o checkpoint que o cobria apagado: só com o banco, os eventos 5 e 6 saem
     * sem âncora e a verificação passa; contra a WORM, a chave 3 fica sem linha.
     */
    @Test
    void lastCheckpointDeletedWithItsEventAlteredIsMissingInTheDatabase() throws SQLException {
      rewriteEvent(a, 5);
      rig.deleteCheckpoint(PRODUCTION, 3);

      VerificationReport databaseOnly = rig.db.verify(PRODUCTION);
      assertThat(databaseOnly.passed()).isTrue();
      assertThat(databaseOnly.notCovered()).contains(Limitation.DELETED_LAST_CHECKPOINTS);
      assertThat(databaseOnly.scope(a).orElseThrow())
          .satisfies(
              result -> assertThat(result.statusOf(4)).isEqualTo(EventStatus.APPROVED),
              result -> assertThat(result.statusOf(5)).isEqualTo(EventStatus.UNANCHORED),
              result -> assertThat(result.statusOf(6)).isEqualTo(EventStatus.UNANCHORED));
      assertOnlyTheWormCatches(Map.of(3L, List.of(Reason.CHECKPOINT_MISSING_IN_DATABASE)));
    }

    /**
     * Cauda apagada, ou todos os checkpoints, com o evento 5 alterado, e o job rodado em seguida: o
     * job para, a rodada seguinte continua parada e não grava nada, e a verificação completa aponta
     * cada chave sem linha.
     */
    @ParameterizedTest(name = "apagados do {0} em diante")
    @ValueSource(longs = {2, 1})
    void deletedTailHaltsTheJobAndEveryDeletedKeyIsMissingInTheDatabase(long from)
        throws SQLException {
      List<String> keys = rig.worm.list("checkpoints/");
      rewriteEvent(a, 5);
      deleteFrom(from);

      assertTheJobStaysHalted(from);
      assertThat(rig.worm.list("checkpoints/")).isEqualTo(keys);

      assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
      assertOnlyTheWormCatches(missingInTheDatabase(from));
    }

    /**
     * Depois da parada, a cadeia reescrita é ancorada de novo por um montador que não lê a WORM,
     * com carimbo legítimo da mesma TSA: só com o banco, tudo sai aprovado; contra a WORM, o id
     * reusado difere e as chaves seguintes ficam sem linha.
     */
    @ParameterizedTest(name = "apagados do {0} em diante")
    @ValueSource(longs = {2, 1})
    void tailAnchoredAgainWithoutReadingTheWormReusesAnIdThatDiffers(long from)
        throws SQLException {
      rewriteEvent(a, 5);
      deleteFrom(from);
      assertTheJobStaysHalted(from);

      long reused =
          rig.db
              .checkpoint(PRODUCTION, rig.db.advancedHeads(PRODUCTION), rig.productionStamps())
              .id();
      assertThat(reused).isEqualTo(from);
      rig.pointRowTo(PRODUCTION, reused, "1");

      VerificationReport databaseOnly = rig.db.verify(PRODUCTION);
      assertThat(databaseOnly.passed()).isTrue();
      assertThat(databaseOnly.totals().approvedEvents()).isEqualTo(8);
      Map<Long, List<Reason>> expected = missingInTheDatabase(from + 1);
      expected.put(reused, List.of(Reason.CHECKPOINT_DIFFERS_FROM_WORM));
      assertOnlyTheWormCatches(expected);
    }

    /**
     * Checkpoint 3 refeito, gravado como segunda versão da chave por quem controla o provedor, e a
     * linha igual a essa segunda versão: a segunda versão reprova, e a linha também, porque a
     * comparação é com a mais antiga.
     */
    @Test
    void rowEqualToTheSecondVersionOfTheKeyFailsOnBothCounts() throws SQLException {
      rig.reset();
      rig.db.clock.set(Instant.parse(start));
      VersionAppendingWorm versioned = new VersionAppendingWorm();
      rig.worm = versioned;
      rig.compliance = new WormCompliance(Duration.ofDays(3650), false);
      anchorEightEvents();
      Instant original = rig.row(PRODUCTION, 3).orElseThrow().header().createdAt();
      rewriteEvent(a, 5);
      forgeFrom(3, id -> original, id -> original.plus(Duration.ofMinutes(4)));
      rig.pointRowTo(PRODUCTION, 3, rig.appendRowAsNewVersion(versioned, PRODUCTION, 3));
      assertThat(rig.row(PRODUCTION, 3).orElseThrow().wormVersionId()).isEqualTo("2");

      assertThat(rig.db.verify(PRODUCTION).passed()).isTrue();
      assertOnlyTheWormCatches(
          Map.of(3L, List.of(Reason.WORM_EXTRA_VERSION, Reason.CHECKPOINT_DIFFERS_FROM_WORM)));
    }

    /** Checkpoint 3 refeito com o carimbo dez minutos antes do 2: reprova nos dois modos. */
    @Test
    void lastCheckpointStampedBeforeThePreviousFailsInBothModes() throws SQLException {
      Instant forged =
          rig.row(PRODUCTION, 2).orElseThrow().tsaGenTime().minus(Duration.ofMinutes(10));
      forgeFrom(3, id -> forged, id -> forged);

      assertThat(reasons(rig.db.verify(PRODUCTION)))
          .isEqualTo(Map.of(3L, List.of(Reason.GEN_TIME_OUT_OF_ORDER)));
      assertThat(reasons(rig.verifyWithWorm(PRODUCTION)))
          .isEqualTo(
              Map.of(
                  3L, List.of(Reason.CHECKPOINT_DIFFERS_FROM_WORM, Reason.GEN_TIME_OUT_OF_ORDER)));
      assertThat(reasons(rig.verifyWithoutTheComparison(PRODUCTION)))
          .as("sem a comparação com a WORM sobra só a ordem dos carimbos")
          .isEqualTo(Map.of(3L, List.of(Reason.GEN_TIME_OUT_OF_ORDER)));
    }

    /**
     * Evento coberto pelo checkpoint do meio alterado, o 2 trocado e o 3 carimbado de novo, horas
     * depois: só com o banco sobra a lacuna, que é sinal e não reprova; contra a WORM, os dois
     * diferem.
     */
    @Test
    void middleCheckpointReplacedAndTheNextRestampedDifferFromTheWorm() throws SQLException {
      Instant first = rig.row(PRODUCTION, 1).orElseThrow().tsaGenTime();
      rewriteEvent(b, 1);
      Instant later = first.plus(Duration.ofHours(3));
      forgeFrom(
          2,
          id -> later.plus(Duration.ofMinutes(5 * (id - 2))),
          id -> later.plus(Duration.ofMinutes(5 * (id - 2))));

      VerificationReport databaseOnly = rig.db.verify(PRODUCTION);
      assertThat(databaseOnly.passed()).isTrue();
      assertThat(databaseOnly.gaps()).containsExactly(new AnchorGap(1, 2, Duration.ofHours(3)));
      assertOnlyTheWormCatches(
          Map.of(
              2L,
              List.of(Reason.CHECKPOINT_DIFFERS_FROM_WORM),
              3L,
              List.of(Reason.CHECKPOINT_DIFFERS_FROM_WORM)));
    }

    // Apoio

    private void forgeFrom(
        long from,
        java.util.function.LongFunction<Instant> createdAt,
        java.util.function.LongFunction<Instant> stampAt)
        throws SQLException {
      rig.db.forgeCheckpoints(PRODUCTION, from, createdAt, stampAt, rig.productionStamps());
      for (long id = from; id <= 3; id++) {
        // A versão da linha continua a original: a diferença que sobra é a do conteúdo
        rig.pointRowTo(PRODUCTION, id, "1");
      }
    }

    private void deleteFrom(long from) throws SQLException {
      for (long id = 3; id >= from; id--) {
        rig.deleteCheckpoint(PRODUCTION, id);
      }
      assertThat(rig.ids(PRODUCTION)).hasSize((int) from - 1);
    }

    /**
     * Duas rodadas depois do ataque: as duas paradas, sem linha nova, com evento novo a ancorar.
     */
    private void assertTheJobStaysHalted(long from) throws SQLException {
      rig.db.clock.advance(Duration.ofMinutes(5));
      for (int round = 1; round <= 2; round++) {
        Checkpointer.Round halted = rig.checkpointer().run(PRODUCTION);
        assertThat(halted.outcome()).isEqualTo(Checkpointer.Outcome.HALTED);
        assertThat(halted.haltReason()).isEqualTo(HaltReason.CHECKPOINTS_MISSING);
        assertThat(rig.ids(PRODUCTION)).hasSize((int) from - 1);
        rig.db.clock.advance(Duration.ofMinutes(5));
      }
      assertThat(rig.halts(PRODUCTION)).containsExactly("checkpoints_missing 3");
    }

    private Map<Long, List<Reason>> missingInTheDatabase(long from) {
      Map<Long, List<Reason>> expected = new LinkedHashMap<>();
      for (long id = from; id <= 3; id++) {
        expected.put(id, List.of(Reason.CHECKPOINT_MISSING_IN_DATABASE));
      }
      return expected;
    }

    private void assertEventsOfTheAttackedCheckpointFail() throws SQLException {
      VerificationReport full = rig.verifyWithWorm(PRODUCTION);
      assertThat(full.scope(a).orElseThrow().statusOf(5)).isEqualTo(EventStatus.FAILED);
      assertThat(full.scope(b).orElseThrow().passed())
          .as("o envelope que o ataque não tocou continua aprovado")
          .isTrue();
    }
  }

  /**
   * Checkpoint de um ambiente no lugar do de outro, na WORM e no banco. Os dois ambientes têm dois
   * checkpoints cada, e cada caso roda nos dois sentidos. O ambiente está no prefixo da chave, no
   * cabeçalho que o {@code checkpoint_hash} cobre e na TSA que carimba.
   */
  @Nested
  @ParameterizedClass(name = "relógio em {0}")
  @ValueSource(
      strings = {"2026-12-19T10:00:00Z", "2026-12-19T10:00:00.500Z", "2026-12-19T10:00:00.123456Z"})
  class CheckpointOfTheOtherEnvironment {

    @Parameter String start;

    private VersionAppendingWorm worm;
    private final Map<String, AuditScope> scopes = new LinkedHashMap<>();

    @BeforeEach
    void twoCheckpointsInEachEnvironment() throws SQLException {
      rig.reset();
      rig.db.clock.set(Instant.parse(start));
      worm = new VersionAppendingWorm();
      rig.worm = worm;
      rig.compliance = new WormCompliance(Duration.ofDays(3650), false);
      for (String environment : List.of(PRODUCTION, SANDBOX)) {
        scopes.put(environment, rig.envelopeWithEvents(environment, 2));
      }
      for (long id = 1; id <= 2; id++) {
        for (String environment : List.of(PRODUCTION, SANDBOX)) {
          assertThat(rig.checkpointer().run(environment).written().id()).isEqualTo(id);
          rig.append(scopes.get(environment), 1);
        }
        rig.db.clock.advance(Duration.ofMinutes(5));
      }
      for (String environment : List.of(PRODUCTION, SANDBOX)) {
        assertThat(rig.verifyWithWorm(environment).passed()).as("controle").isTrue();
        assertThat(rig.db.verify(environment).passed()).as("controle").isTrue();
      }
    }

    /** Objeto de um ambiente como versão mais antiga da chave do outro: a linha difere. */
    @ParameterizedTest(name = "na chave de {0}")
    @ValueSource(strings = {PRODUCTION, SANDBOX})
    void objectUnderTheKeyOfTheOtherEnvironmentDiffersFromTheRow(String target)
        throws SQLException {
      putTheObjectOfTheOther(target);

      assertThat(rig.db.verify(target).passed()).isTrue();
      VerificationReport full = rig.verifyWithWorm(target);
      assertThat(full.passed()).isFalse();
      assertThat(reasons(full)).isEqualTo(Map.of(2L, List.of(Reason.CHECKPOINT_DIFFERS_FROM_WORM)));
      assertThat(rig.verifyWithoutTheComparison(target).passed())
          .as("sem a comparação com a WORM, o objeto trocado passa")
          .isTrue();
      assertThat(rig.verifyWithWorm(other(target)).passed()).as("o outro ambiente").isTrue();
    }

    /**
     * A linha do banco também trocada pela do outro ambiente, com a coluna {@code environment}
     * reescrita: o hash do cabeçalho, o anterior e o carimbo da outra TSA reprovam junto com a
     * diferença da WORM, e as folhas são de escopos do outro ambiente.
     */
    @ParameterizedTest(name = "na linha e na chave de {0}")
    @ValueSource(strings = {PRODUCTION, SANDBOX})
    void rowAndObjectOfTheOtherEnvironmentFailOnTheHashThePreviousAndTheStamp(String target)
        throws SQLException {
      putTheObjectOfTheOther(target);
      rig.db.attack(admin -> {
        VerifyDatabase.deleteCheckpoint(admin, target, 2);
        VerifyDatabase.exec(
            admin,
            "INSERT INTO public.audit_checkpoint (environment, id, created_at, leaf_count,"
                + " merkle_root, prev_checkpoint_hash, checkpoint_hash, tsa_token, tsa_gen_time,"
                + " worm_key, worm_version_id) SELECT ?, id, created_at, leaf_count, merkle_root,"
                + " prev_checkpoint_hash, checkpoint_hash, tsa_token, tsa_gen_time, ?,"
                + " worm_version_id FROM public.audit_checkpoint WHERE environment = ? AND id = 2",
            target,
            AnchorRig.wormKey(target, 2),
            other(target));
        return VerifyDatabase.exec(
            admin,
            "INSERT INTO public.audit_checkpoint_leaf (environment, checkpoint_id, leaf_index,"
                + " scope_type, scope_id, seq, head_hash, proof) SELECT ?, checkpoint_id,"
                + " leaf_index, scope_type, scope_id, seq, head_hash, proof"
                + " FROM public.audit_checkpoint_leaf WHERE environment = ? AND checkpoint_id = 2",
            target,
            other(target));
      });

      VerificationReport full = rig.verifyWithWorm(target);
      assertThat(full.passed()).isFalse();
      assertThat(reasons(full)).containsOnlyKeys(2L);
      assertThat(reasons(full).get(2L))
          .containsExactlyInAnyOrder(
              Reason.CHECKPOINT_DIFFERS_FROM_WORM,
              Reason.STAMP_UNTRUSTED_TSA,
              Reason.STAMP_DIGEST_MISMATCH,
              Reason.CHECKPOINT_HASH_MISMATCH,
              Reason.PREV_CHECKPOINT_MISMATCH);
      assertThat(full.scope(scopes.get(other(target))).orElseThrow().findings())
          .as("o escopo da folha herda os motivos do checkpoint, e tem o dele")
          .extracting(Finding::reason)
          .containsExactlyInAnyOrder(
              Reason.LEAF_FROM_OTHER_ENVIRONMENT,
              Reason.CHECKPOINT_DIFFERS_FROM_WORM,
              Reason.STAMP_UNTRUSTED_TSA,
              Reason.STAMP_DIGEST_MISMATCH,
              Reason.CHECKPOINT_HASH_MISMATCH,
              Reason.PREV_CHECKPOINT_MISMATCH);
      assertThat(rig.verifyWithWorm(other(target)).passed()).as("o outro ambiente").isTrue();
    }

    /**
     * Só o ambiente do cabeçalho muda: o {@code checkpoint_hash} gravado é o do mesmo cabeçalho com
     * o outro ambiente. O carimbo, o anterior e as folhas continuam certos, e o banco reprova só
     * pelo hash. Sem o ambiente no cabeçalho, os dois hashes são iguais e nada reprova.
     */
    @ParameterizedTest(name = "na linha de {0}")
    @ValueSource(strings = {PRODUCTION, SANDBOX})
    void hashOfTheSameHeaderInTheOtherEnvironmentFailsOnTheHashAlone(String target)
        throws SQLException {
      TrailSource.Checkpoint last = rig.db.checkpoints(target).getLast();
      assertThat(headerOf(target, last).hash())
          .as("controle: no próprio ambiente, o cabeçalho dá o hash gravado")
          .isEqualTo(last.checkpointHash());
      rig.db.attack(admin ->
          VerifyDatabase.exec(
              admin,
              "UPDATE public.audit_checkpoint SET checkpoint_hash = ?"
                  + " WHERE environment = ? AND id = ?",
              headerOf(other(target), last).hash(),
              target,
              last.id()));

      assertThat(reasons(rig.db.verify(target)))
          .isEqualTo(Map.of(2L, List.of(Reason.CHECKPOINT_HASH_MISMATCH)));
      assertThat(rig.verifyWithWorm(other(target)).passed()).as("o outro ambiente").isTrue();
    }

    private static CheckpointHeader headerOf(String environment, TrailSource.Checkpoint row) {
      return new CheckpointHeader(
          environment,
          row.id(),
          row.createdAt(),
          row.leafCount(),
          row.merkleRoot(),
          row.prevCheckpointHash());
    }

    /**
     * Objeto do outro ambiente na próxima chave livre: o job lê a última chave, recusa o objeto e
     * para, sem gravar linha a partir dele, e a chave fica sem linha na verificação completa.
     */
    @ParameterizedTest(name = "na próxima chave de {0}")
    @ValueSource(strings = {PRODUCTION, SANDBOX})
    void objectOfTheOtherEnvironmentInTheNextKeyHaltsTheJob(String target) throws SQLException {
      assertThat(rig.checkpointer().run(other(target)).written().id()).isEqualTo(3);
      worm.putIfAbsent(AnchorRig.wormKey(target, 3), rig.wormObject(other(target), 3));

      Checkpointer.Round round = rig.checkpointer().run(target);

      assertThat(round.outcome()).isEqualTo(Checkpointer.Outcome.HALTED);
      assertThat(round.haltReason()).isEqualTo(HaltReason.WORM_OBJECT_INVALID);
      assertThat(rig.halts(target)).containsExactly("worm_object_invalid 3");
      assertThat(rig.halts(other(target))).isEmpty();
      assertThat(rig.ids(target)).containsExactly(1L, 2L);
      assertThat(reasons(rig.verifyWithWorm(target)))
          .isEqualTo(Map.of(3L, List.of(Reason.CHECKPOINT_MISSING_IN_DATABASE)));
    }

    private void putTheObjectOfTheOther(String target) {
      VersionAppendingWorm replaced = new VersionAppendingWorm();
      for (String key : worm.list("checkpoints/")) {
        boolean attacked = key.equals(AnchorRig.wormKey(target, 2));
        replaced.putIfAbsent(
            key, attacked ? rig.wormObject(other(target), 2) : worm.read(key, "1").orElseThrow());
      }
      rig.worm = replaced;
    }

    private static String other(String environment) {
      return environment.equals(PRODUCTION) ? SANDBOX : PRODUCTION;
    }
  }

  /**
   * Dado pessoal: todos os tipos do catálogo real gravados com canários, três checkpoints e uma
   * destruição de chave, sobre a mesma WORM; e a força bruta sobre os HMACs da trilha, antes e
   * depois da destruição.
   */
  @Nested
  @ParameterizedClass(name = "relógio em {0}")
  @ValueSource(
      strings = {"2026-12-19T10:00:00Z", "2026-12-19T10:00:00.500Z", "2026-12-19T10:00:00.123456Z"})
  class PersonalDataOfTheSigner {

    /** Sem este campo, o JUnit não entrega o relógio ao método que monta cada rodada. */
    @Parameter String start;

    private static final AuditCanaries CANARIES = new AuditCanaries();
    private static final AtomicInteger REFUSED_IN_THE_CLEAR = new AtomicInteger();

    private static AuditApp api;
    private static AuditApp worker;
    private static CapturedLogs logs;
    private static KeystorePostgres keystore;
    private static KmsPort kms;
    private static Path wormRoot;
    private static DestructionFixture fixture;
    private static KeyService keys;
    private static UUID organization;
    private static Tenant tenant;
    private static final byte[] IMAGE = TestMasterKeys.randomBytes(64);

    /** Uma vez para os três relógios: as aplicações, o keystore e o KMS. */
    @BeforeAll
    static void startTheApplications(@TempDir Path directory) throws SQLException {
      keystore = KeystorePostgres.migrate(KEYSTORE);
      kms = TestMasterKeys.write(directory.resolve("kms")).kms();
      wormRoot = directory;
      api = AuditApp.start(POSTGRES, rig.db.database, "app_api", 2);
      worker = AuditApp.start(POSTGRES, rig.db.database, "app_worker", 2);
      // A subida das aplicações configura o log: antes dela não há o que capturar
      logs = CapturedLogs.start();
    }

    /** Para cada relógio, a trilha vazia, uma WORM nova, uma organização e uma conta novas. */
    @BeforeParameterizedClassInvocation
    static void everyTypeThreeCheckpointsAndADestroyedKey(String start) throws SQLException {
      rig.reset();
      rig.db.clock.set(Instant.parse(start));
      REFUSED_IN_THE_CLEAR.set(0);
      MigratedPostgres database = rig.db.database;
      fixture =
          DestructionFixture.start(
              database, keystore, kms, wormRoot.resolve("worm-" + UUID.randomUUID()));
      rig.worm = fixture.worm();
      keys = fixture.keyService(rig.db.clock);
      organization = AuditFixtures.organization(database);
      tenant = AuditFixtures.account(database, organization, PRODUCTION);

      ProofSigner signer = signer();
      AuditScope account = AuditScope.account(tenant.accountId());
      AuditScope organizationScope = AuditScope.organization(organization);
      api.startChain(tenant.account(), account);
      api.startChain(tenant.org(), organizationScope);
      for (long id = 1; id <= 2; id++) {
        appendEveryType(signer, account, organizationScope);
        assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(id);
        advance(Duration.ofMinutes(5));
      }
      destroy(signer);
      assertThat(rig.checkpointer().run(PRODUCTION).written().id()).isEqualTo(3);
      advance(Duration.ofMinutes(5));
    }

    /** O log lido no fim cobre todos os casos do grupo, em qualquer ordem de execução. */
    @AfterAll
    static void theWholeLogHasNoPersonalValue() {
      if (logs != null) {
        String log = String.join("\n", logs.lines());
        logs.close();
        assertThat(log).contains("anchor round");
        assertThat(personalDataIn(Map.of("log", log))).isEmpty();
      }
    }

    @AfterAll
    static void stopTheApplications() {
      for (AuditApp app : Arrays.asList(api, worker)) {
        if (app != null) {
          app.close();
        }
      }
    }

    private static ProofSigner signer() throws SQLException {
      advance(Duration.ZERO);
      return ProofSigner.create(api, rig.db.database, tenant, keys);
    }

    private static void advance(Duration step) {
      rig.db.clock.advance(step);
      api.clock().set(rig.db.clock.instant());
      worker.clock().set(rig.db.clock.instant());
    }

    /** Cada tipo com todos os campos: o pessoal vai como HMAC do canário, a imagem como SHA-256. */
    private static void appendEveryType(
        ProofSigner signer, AuditScope account, AuditScope organizationScope) {
      AuditHmac hmac = new AuditHmac(new TrailHmac(keys));
      for (EventType type : AuditCatalog.types()) {
        if (type.name().equals(AuditEventTypes.SIGNER_KEY_DESTROYED)) {
          // Gravado pela destruição de verdade
          continue;
        }
        Map<String, Object> data =
            AuditCanaries.validPayload(
                type,
                field ->
                    hmac.of(
                        signer.keyRef(), field.personal(), CANARIES.forField(field.personal())));
        type.fields().values().stream()
            .filter(field -> field.shape() == AuditCatalog.Shape.SHA256)
            .forEach(field ->
                data.put(field.name(), sha256(new String(IMAGE, StandardCharsets.ISO_8859_1))));
        AuditScope scope =
            switch (type.name().substring(0, type.name().indexOf('.'))) {
              case "account", "credential", "subject_request", "panel_user", "support_session" ->
                  account;
              case "organization" -> organizationScope;
              default -> signer.envelope();
            };
        TenantScope context = scope == organizationScope ? tenant.org() : tenant.account();
        AuditActor actor =
            type.automatic()
                ? AuditActor.platform("proof-suite")
                : AuditActor.operator(UUID.randomUUID());
        api.append(context, actor, scope, type.name(), data);
        for (AuditCatalog.Field field : type.fields().values()) {
          if (field.personal() != null) {
            Map<String, Object> inTheClear = new LinkedHashMap<>(data);
            inTheClear.put(field.name(), CANARIES.forField(field.personal()));
            tryInTheClear(context, actor, scope, type, inTheClear);
          }
        }
      }
    }

    /**
     * Quem grava erra e passa o valor em claro. O catálogo recusa; se aceitasse, o evento ficaria
     * gravado, e a varredura o acharia.
     */
    private static void tryInTheClear(
        TenantScope context,
        AuditActor actor,
        AuditScope scope,
        EventType type,
        Map<String, Object> data) {
      try {
        api.append(context, actor, scope, type.name(), data);
      } catch (AuditRejectedException e) {
        assertThat(e.reason()).isEqualTo(AuditRejectedException.Reason.INVALID_FIELD);
        REFUSED_IN_THE_CLEAR.incrementAndGet();
      }
    }

    private static void destroy(ProofSigner signer) {
      UUID operator = UUID.randomUUID();
      DataSource main = worker.context().getBean(DataSource.class);
      ActorContext.run(
          AuditActor.operator(operator),
          () ->
              fixture
                  .destruction(
                      keys,
                      main,
                      worker.tenants(),
                      ProofSigner.resolver(rig.adminDataSource()),
                      new KeyDestroyedEventHook(worker.trail()),
                      null)
                  .destroy(
                      signer.keyRef(),
                      KeyEnvironment.PRODUCTION,
                      DestructionReason.DATA_SUBJECT,
                      rig.db.clock.instant(),
                      new DestructionActor("operator", operator, null)));
    }

    // Varredura

    /** As quatro tabelas da trilha como texto, e cada carimbo como bytes. */
    private static Map<String, String> tables(Connection admin) throws SQLException {
      Map<String, String> text = new LinkedHashMap<>();
      for (String table :
          List.of("audit_event", "audit_chain", "audit_checkpoint", "audit_checkpoint_leaf")) {
        text.put(table, rowsAsText(admin, "SELECT t::text FROM public." + table + " t"));
      }
      StringBuilder tokens = new StringBuilder();
      try (Statement statement = admin.createStatement();
          ResultSet row = statement.executeQuery("SELECT tsa_token FROM public.audit_checkpoint")) {
        while (row.next()) {
          tokens.append(new String(row.getBytes(1), StandardCharsets.ISO_8859_1)).append('\n');
        }
      }
      text.put("audit_checkpoint.tsa_token", tokens.toString());
      return text;
    }

    /** Chave e conteúdo de cada versão de cada objeto da WORM, por prefixo. */
    private static Map<String, String> worm(WormPort worm) {
      Map<String, String> text = new LinkedHashMap<>();
      for (String prefix : List.of("checkpoints/", "tombstones/")) {
        StringBuilder objects = new StringBuilder();
        for (String key : worm.list(prefix)) {
          for (String version : worm.versions(key)) {
            byte[] content = worm.read(key, version).orElseThrow();
            objects.append(key).append(' ');
            objects.append(new String(content, StandardCharsets.UTF_8)).append('\n');
            if (prefix.equals("checkpoints/")) {
              Map<?, ?> object = (Map<?, ?>) Jcs.parse(new String(content, StandardCharsets.UTF_8));
              byte[] token = Base64.getDecoder().decode((String) object.get("tsa_token"));
              objects.append(new String(token, StandardCharsets.ISO_8859_1)).append('\n');
            }
          }
        }
        text.put(prefix, objects.toString());
      }
      return text;
    }

    private static String metrics() {
      List<MeterRegistry> registries = new ArrayList<>(List.of(rig.registry));
      for (AuditApp app : List.of(api, worker)) {
        registries.addAll(app.context().getBeansOfType(MeterRegistry.class).values());
      }
      StringBuilder text = new StringBuilder();
      for (MeterRegistry registry : registries) {
        for (Meter meter : registry.getMeters()) {
          text.append(meter.getId()).append(' ').append(meter.getId().getDescription());
          meter.measure().forEach(measurement -> text.append(' ').append(measurement));
          text.append('\n');
        }
      }
      return text.toString();
    }

    private static Map<String, String> everySource() throws SQLException {
      Map<String, String> sources = new LinkedHashMap<>();
      try (Connection admin = rig.db.database.admin()) {
        sources.putAll(tables(admin));
      }
      sources.putAll(worm(rig.worm));
      sources.put("log", String.join("\n", logs.lines()));
      sources.put("metrics", metrics());
      return sources;
    }

    /** Formas de canário e da imagem que aparecem em cada fonte; fonte limpa não entra. */
    private static Map<String, List<String>> personalDataIn(Map<String, String> sources) {
      Map<String, List<String>> found = new LinkedHashMap<>();
      sources.forEach((name, text) -> {
        List<String> forms = new ArrayList<>(CANARIES.foundIn(text));
        for (String image :
            List.of(
                HexFormat.of().formatHex(IMAGE),
                Base64.getEncoder().encodeToString(IMAGE),
                new String(IMAGE, StandardCharsets.ISO_8859_1))) {
          if (text.contains(image)) {
            forms.add("image");
          }
        }
        if (!forms.isEmpty()) {
          found.put(name, forms);
        }
      });
      return found;
    }

    /**
     * Nenhum canário em nenhuma forma nas quatro tabelas, no carimbo, em cada objeto de {@code
     * checkpoints/} e de {@code tombstones/}, no log da suíte e nas métricas; a trilha varrida é a
     * que a verificação completa aprova.
     */
    @Test
    void noPersonalValueReachesTheTrailTheWormTheLogOrTheMetrics() throws SQLException {
      VerificationReport full = rig.verifyWithWorm(PRODUCTION);
      assertThat(full.passed()).as("controle: a trilha varrida é íntegra").isTrue();
      Map<String, String> sources = everySource();

      assertThat(sources).allSatisfy((name, text) -> assertThat(text).as(name).isNotBlank());
      assertThat(sources.get("audit_event"))
          .contains(AuditCatalog.types().stream().map(EventType::name).toList());
      assertThat(sources.get("log")).contains("anchor round");
      assertThat(sources.get("metrics")).contains("okei.anchor.alerts");
      assertThat(rig.worm.list("checkpoints/")).hasSize(3);
      assertThat(rig.worm.list("tombstones/")).isNotEmpty();
      assertThat(personalDataIn(sources)).isEmpty();
      assertThat(REFUSED_IN_THE_CLEAR).as("tentativas em claro recusadas").hasPositiveValue();
    }

    /** Todo campo pessoal gravado é um HMAC de 64 hexadecimais minúsculos. */
    @Test
    void everyPersonalFieldInTheTrailIsAnHmac() throws SQLException {
      Set<PersonalField> checked = EnumSet.noneOf(PersonalField.class);
      try (Connection admin = rig.db.database.admin();
          Statement statement = admin.createStatement();
          ResultSet row =
              statement.executeQuery("SELECT event_type, payload::text FROM public.audit_event")) {
        while (row.next()) {
          Map<?, ?> payload = (Map<?, ?>) Jcs.parse(row.getString(2));
          for (AuditCatalog.Field field :
              AuditCatalog.type(row.getString(1)).orElseThrow().fields().values()) {
            if (field.personal() != null && payload.get(field.name()) != null) {
              assertThat((String) payload.get(field.name()))
                  .as(row.getString(1) + "." + field.name())
                  .matches("[0-9a-f]{64}");
              checked.add(field.personal());
            }
          }
        }
      }
      Set<PersonalField> catalog = EnumSet.noneOf(PersonalField.class);
      AuditCatalog.types().stream()
          .flatMap(type -> type.fields().values().stream())
          .filter(field -> field.personal() != null)
          .forEach(field -> catalog.add(field.personal()));
      assertThat(catalog).hasSizeGreaterThanOrEqualTo(8);
      assertThat(checked).as("cada campo pessoal do catálogo aparece na trilha").isEqualTo(catalog);
    }

    /** Controle da varredura: um canário plantado em cada fonte aparece, e só nela. */
    @Test
    void aValuePlantedInAnySourceIsFound() throws SQLException {
      String email = CANARIES.text.get("email");
      byte[] bytes = email.getBytes(StandardCharsets.UTF_8);
      try (Connection admin = rig.db.database.admin()) {
        admin.setAutoCommit(false);
        VerifyDatabase.exec(admin, "SET LOCAL session_replication_role = replica");
        VerifyDatabase.exec(
            admin,
            "UPDATE public.audit_event SET payload = jsonb_build_object('note', ?::text)",
            email);
        VerifyDatabase.exec(admin, "UPDATE public.audit_checkpoint SET tsa_token = ?", bytes);
        assertThat(personalDataIn(tables(admin)))
            .containsOnlyKeys("audit_event", "audit_checkpoint", "audit_checkpoint.tsa_token");
        admin.rollback();
      }

      VersionAppendingWorm planted = new VersionAppendingWorm();
      planted.putIfAbsent("tombstones/production/planted", bytes);
      assertThat(personalDataIn(worm(planted))).containsOnlyKeys("tombstones/");
      planted.putIfAbsent(
          "checkpoints/production/planted",
          ("{\"tsa_token\":\"" + Base64.getEncoder().encodeToString(bytes) + "\"}")
              .getBytes(StandardCharsets.UTF_8));
      assertThat(personalDataIn(worm(planted))).containsOnlyKeys("checkpoints/", "tombstones/");

      assertThat(personalDataIn(Map.of("log", "destination=" + email))).containsOnlyKeys("log");
      assertThat(personalDataIn(Map.of("image", new String(IMAGE, StandardCharsets.ISO_8859_1))))
          .containsOnlyKeys("image");
    }

    /**
     * O objeto do checkpoint tem uma lista fixa de campos, e o {@code environment} é o único do
     * cabeçalho além de id, hashes, contagem e instante. O objeto da lápide tem três campos. Nenhum
     * traz nome de conta ou de organização, nem {@code organization_id} ou {@code account_id}.
     *
     * <p>O id opaco do escopo da folha é o único lugar em que um id de conta ou de organização
     * aparece, e só nas cadeias desses dois tipos, em que o escopo é a própria conta ou a própria
     * organização. A folha de envelope não diz de quem o envelope é.
     */
    @Test
    void wormObjectsCarryTheEnvironmentAndOpaqueScopesAndNoOtherTenantData() {
      List<String> tenantScopes = new ArrayList<>();
      for (String key : rig.worm.list("checkpoints/")) {
        Map<String, Object> object = wormObject(key);
        assertThat(object)
            .containsOnlyKeys("checkpoint_hash", "header", "leaves", "tsa_gen_time", "tsa_token");
        Map<?, ?> header = (Map<?, ?>) object.get("header");
        assertThat(header.keySet())
            .map(String::valueOf)
            .containsExactlyInAnyOrder(
                "created_at",
                "environment",
                "id",
                "leaf_count",
                "merkle_root",
                "prev_checkpoint_hash");
        assertThat(header.get("environment")).isEqualTo(PRODUCTION);
        for (Object value : (List<?>) object.get("leaves")) {
          Map<?, ?> leaf = (Map<?, ?>) value;
          assertThat(leaf.keySet())
              .map(String::valueOf)
              .containsExactlyInAnyOrder("hash", "index", "proof", "scope", "seq");
          String scope = (String) leaf.get("scope");
          if (!scope.startsWith("envelope:")) {
            tenantScopes.add(scope);
          }
        }
      }
      for (String key : rig.worm.list("tombstones/")) {
        assertThat(wormObject(key)).containsOnlyKeys("key_ref", "destroyed_at", "reason");
      }

      String everything = String.join("\n", worm(rig.worm).values());
      assertThat(everything)
          .doesNotContain("organization_id", "account_id")
          .doesNotContain("Account " + tenant.accountId(), "Organization " + organization);
      assertThat(tenantScopes)
          .containsOnly("account:" + tenant.accountId(), "organization:" + organization);
      for (String scope : tenantScopes) {
        everything = everything.replace("\"" + scope + "\"", "");
      }
      assertThat(everything).doesNotContain(tenant.accountId().toString(), organization.toString());
    }

    /**
     * Nome de organização, de conta e de documento e {@code external_reference} de envelope e de
     * signatário, lidos do banco principal: nenhum chega à trilha, à WORM, ao log ou às métricas.
     * No controle, cada um deles posto num objeto da WORM aparece na varredura.
     */
    @Test
    void namesAndExternalReferencesOfTheTenantReachNoSource() throws SQLException {
      Map<String, String> sources = everySource();
      for (Map.Entry<String, String> column :
          Map.of(
                  "organization.name", "SELECT name FROM public.organization",
                  "account.name", "SELECT name FROM public.account",
                  "document.name", "SELECT name FROM public.document",
                  "envelope.external_reference", "SELECT external_reference FROM public.envelope",
                  "signer.external_reference", "SELECT external_reference FROM public.signer")
              .entrySet()) {
        List<String> values;
        try (Connection admin = rig.db.database.admin()) {
          values = rowsAsText(admin, column.getValue()).lines().toList();
        }
        assertThat(values).as(column.getKey() + " no banco").isNotEmpty().doesNotContain("null");
        for (String value : values) {
          assertThat(value).as(column.getKey()).isNotBlank();
          assertThat(sources)
              .allSatisfy((name, text) -> assertThat(text).as(name).doesNotContain(value));
          VersionAppendingWorm planted = new VersionAppendingWorm();
          planted.putIfAbsent(
              "tombstones/production/planted", value.getBytes(StandardCharsets.UTF_8));
          assertThat(worm(planted).get("tombstones/")).contains(value);
        }
      }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> wormObject(String key) {
      assertThat(rig.worm.versions(key)).hasSize(1);
      byte[] content = rig.worm.read(key, rig.worm.versions(key).getFirst()).orElseThrow();
      return (Map<String, Object>) Jcs.parse(new String(content, StandardCharsets.UTF_8));
    }

    // Força bruta

    /**
     * Signatário com e-mail, telefone, CPF, data de nascimento, IP e geolocalização na trilha só
     * como HMAC. O atacante tem o banco principal, o keystore e o KMS. Antes da destruição, a busca
     * acha os seis valores: é o que separa "chave destruída" de "busca errada". Depois, com as
     * chaves que restam, não acha nenhum, a coluna cifrada não abre, e a cadeia do envelope
     * continua passando com o evento da destruição nela.
     */
    @Test
    void bruteForceFindsEveryValueBeforeTheDestructionAndNoneAfter() throws SQLException {
      ProofSigner victim = signer();
      Tenant sandbox = AuditFixtures.account(rig.db.database, organization, SANDBOX);
      List<ProofSigner> others =
          List.of(
              signer(),
              ProofSigner.create(
                  api,
                  rig.db.database,
                  AuditFixtures.account(rig.db.database, organization, PRODUCTION),
                  keys),
              ProofSigner.create(api, rig.db.database, sandbox, keys));
      Map<PersonalField, String> stored;
      List<byte[]> before;
      try (Connection main = rig.db.database.admin();
          Connection keystore = fixture.keystore().admin()) {
        stored = victim.storedHmacs(main);
        before = TrailAttacker.trailSubkeys(keystore, fixture.kms());
        assertThat(
                ProofSigner.bruteForce(
                    stored, TrailAttacker.trailSubkeyOf(victim.keyRef(), keystore, fixture.kms())))
            .as("controle positivo: os seis valores verdadeiros, só com a chave do signatário")
            .isEqualTo(victim.values());
        assertThat(victim.decrypt(main, keys, "email_enc"))
            .isEqualTo(victim.values().get(PersonalField.EMAIL));
        assertThat(
                ProofSigner.bruteForce(
                    stored,
                    TrailAttacker.subkeysWithLabel(keystore, fixture.kms(), "another-label")))
            .as("com a subchave errada, a busca não acha nada: o controle positivo não é acaso")
            .isEmpty();
      }

      destroy(victim);

      try (Connection main = rig.db.database.admin();
          Connection keystore = fixture.keystore().admin()) {
        List<byte[]> after = TrailAttacker.trailSubkeys(keystore, fixture.kms());
        assertThat(after).hasSize(before.size() - 1).hasSizeGreaterThanOrEqualTo(others.size());
        assertThat(victim.storedHmacs(main)).as("a trilha não muda").isEqualTo(stored);
        assertThat(ProofSigner.bruteForce(stored, after)).isEmpty();
        assertThat(ProofSigner.bruteForce(others.getFirst().storedHmacs(main), after))
            .as("a mesma busca ainda acha os valores de quem tem chave")
            .isEqualTo(others.getFirst().values());
        assertThatThrownBy(() -> victim.decrypt(main, keys, "email_enc"))
            .isInstanceOf(SignerKeyUnavailableException.class);
        assertThat(AuditFixtures.events(main, PRODUCTION, victim.envelope()))
            .extracting(StoredEvent::type)
            .containsExactly(
                AuditEventTypes.SIGNER_ADDED,
                AuditEventTypes.EVIDENCE_DATA_COLLECTED,
                AuditEventTypes.SIGNER_KEY_DESTROYED);
      }
      assertThat(rig.db.chain(PRODUCTION, victim.envelope()).passed()).isTrue();
      assertThat(everySource())
          .allSatisfy((name, text) ->
              assertThat(text)
                  .as("valor em claro em " + name)
                  .doesNotContain(victim.values().values()));
    }
  }

  // Apoio comum

  /** Reprova contra a WORM com esses motivos e nenhum outro, e passa com a comparação desligada. */
  private static void assertOnlyTheWormCatches(Map<Long, List<Reason>> expected)
      throws SQLException {
    VerificationReport full = rig.verifyWithWorm(PRODUCTION);
    assertThat(full.passed()).isFalse();
    assertThat(reasons(full)).isEqualTo(expected);
    assertThat(rig.verifyWithoutTheComparison(PRODUCTION).passed())
        .as("sem a comparação com a WORM, o ataque passa")
        .isTrue();
  }

  private static String rowsAsText(Connection connection, String sql) throws SQLException {
    StringBuilder text = new StringBuilder();
    try (Statement statement = connection.createStatement();
        ResultSet row = statement.executeQuery(sql)) {
      while (row.next()) {
        text.append(row.getString(1)).append('\n');
      }
    }
    return text.toString();
  }

  private static Map<Long, List<Reason>> reasons(VerificationReport report) {
    Map<Long, List<Reason>> found = new LinkedHashMap<>();
    for (CheckpointFinding finding : report.checkpointFindings()) {
      found.put(finding.checkpointId(), finding.reasons());
    }
    return found;
  }

  /** Altera o payload do evento e recalcula a cadeia dele em diante, como quem tem o banco. */
  private static void rewriteEvent(AuditScope scope, long seq) throws SQLException {
    List<Event> events = new ArrayList<>(rig.db.events(PRODUCTION, scope));
    Event original = events.get((int) seq - 1);
    events.set(
        (int) seq - 1,
        new Event(
            original.seq(),
            original.organizationId(),
            original.accountId(),
            original.prevHash(),
            original.hash(),
            original.type(),
            original.occurredAt(),
            original.actorType(),
            original.actorId(),
            original.onBehalfOf(),
            "{\"n\": 777}"));
    rig.db.rewrite(PRODUCTION, scope, events);
    assertThat(rig.db.events(PRODUCTION, scope).get((int) seq - 1).hash())
        .isNotEqualTo(original.hash());
  }
}
