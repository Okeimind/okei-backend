package io.github.okeimind.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.platform.commons.annotation.Testable;
import org.junit.platform.commons.support.AnnotationSupport;

/**
 * Mapa da prova da trilha: cada controle da trilha, da âncora e do keystore, e cada cenário da
 * prova, com o teste que o exercita. A lista é escrita aqui de propósito. Um teste renomeado,
 * apagado ou desligado deixa a linha dele vermelha, e um controle novo entra com a linha dele.
 *
 * <p>A conferência é de existência: o teste citado existe, é um teste e não está desligado. Se ele
 * prova o que a linha diz é leitura de quem revisa.
 */
class ProofCoverageTest {

  private static final String ROOT = "io.github.okeimind.";
  private static final String PROOF = "audit.AuditProofIT$";
  private static final String REWRITTEN = PROOF + "RewrittenTrailAgainstTheWorm#";
  private static final String CROSSED = PROOF + "CheckpointOfTheOtherEnvironment#";
  private static final String PERSONAL = PROOF + "PersonalDataOfTheSigner#";

  /** Controle, e os testes que falham sem ele. */
  private static final Map<String, List<String>> CONTROLS = new LinkedHashMap<>();

  /** Cenário da prova, e os testes que o cobrem. */
  private static final Map<String, List<String>> SCENARIOS = new LinkedHashMap<>();

  static {
    // Keystore e destruição de chave
    control(
        "ordem da destruição: WORM, principal, keystore",
        "privacy.KeyDestructionCrashIT#crashAfterEachStepLeavesTheExpectedStateAndRepeatingCompletesIt",
        "privacy.KeyDestructionCrashIT#readOnlyWormWritesNothing");
    control(
        "destruição recusada com transação aberta",
        "privacy.KeyServiceIT#destructionInsideAMainTransactionIsRefusedBeforeAnyWrite");
    control(
        "AAD do embrulho com o ambiente, a conta e o key_ref",
        "privacy.KeyServiceIT#environmentChangedFromProductionToSandboxOnTheRowDoesNotOpen",
        "privacy.KeyServiceIT#environmentChangedFromSandboxToProductionOnTheRowDoesNotOpen",
        "privacy.KeyServiceIT#accountChangedOnTheRowItselfDoesNotOpen",
        "privacy.KeyServiceIT#wrappedKeyCopiedToAnotherAccountDoesNotOpen",
        "privacy.KeyServiceIT#wrappedKeyCopiedToAnotherKeyRefOfTheSameAccountDoesNotOpen");
    control(
        "AAD v1 da cifra de campo",
        "privacy.crypto.FieldCryptoTest#aadOfAFixedBindingIsTheLiteralVector",
        "privacy.crypto.FieldCryptoTest#ciphertextOpensOnlyWithTheBindingItWasSealedWith");
    control(
        "HMAC da trilha com a subchave do signatário",
        "privacy.crypto.TrailHmacTest"
            + "#hmacIsTheHmacSha256OfTheUtf8BytesWithTheTrailSubkeyInLowercaseHex",
        PERSONAL + "bruteForceFindsEveryValueBeforeTheDestructionAndNoneAfter");
    control(
        "união das lápides nas três fontes",
        "privacy.TombstoneUnionIT#onlyTheMainTombstoneSurvivesAndTheUnionRemovesTheKeyAndCompletesTheOthers",
        "privacy.TombstoneUnionIT#onlyTheTombstoneLogSurvivesAndRebuildsTheReasonInTheOtherTwo",
        "privacy.TombstoneUnionIT#onlyTheWormSurvivesAndTheUnionRemovesTheRestoredKey");
    control(
        "verificador de destruição, quatro itens",
        "privacy.DestructionVerifierIT#destroyedKeyBackInTheKeystoreIsPresent",
        "privacy.DestructionVerifierIT#tombstoneInOneSourceOnlyIsIncompleteForEachSource",
        "audit.DestructionVerifierEventIT#tombstoneWithoutEventFailsOnlyWithItemThree",
        "privacy.DestructionVerifierIT#secondVersionOfATombstoneObjectIsAnExtraVersionForInvestigation");
    control(
        "reescrita diária do keystore por partição",
        "privacy.KeystoreRewriteIT#destroyedKeyThatWasTheLastTupleOfThePageLeavesEveryPartitionAfterTheRound",
        "privacy.KeystoreRewriteIT#rewriteOfOnePartitionLocksOnlyThatPartitionAndOtherReadsDoNotWait");
    control(
        "ciclo de WAL depois da reescrita",
        "privacy.KeystoreWalCycleIT#withoutTheCycleARecycledSegmentKeepsTheKeyAndTheCycleRemovesIt",
        "privacy.KeystoreWorkerWalCycleIT#rewriteBeanOfTheWorkerRunsTheWalCycleAfterTheLastPartition");
    control(
        "search_path fixo nas funções do keystore",
        "privacy.KeystorePartitionGuardIT#destroyFunctionWithPublicFirstInItsSearchPathIsFlagged",
        "privacy.KeystorePartitionGuardIT#destroyFunctionWithAnExtraSettingIsFlagged");

    // Trilha
    control(
        "evento imutável: gatilho e grants de audit_event",
        "audit.AuditImmutabilityIT#runtimeRoleCannotUpdateDeleteOrTruncateEvents",
        "audit.AuditImmutabilityIT#ownerAndAdministratorCannotUpdateDeleteOrTruncateEvents");
    control(
        "gatilho da cabeça da cadeia",
        "audit.AuditChainHeadIT#advancingTheHeadWithoutAnEventIsRefused",
        "audit.AuditChainHeadIT#eventLeftBehindTheHeadIsRefusedAtCommit");
    control(
        "append só dentro da transação de quem chama",
        "audit.AuditActorIT#appendAndStartChainOutsideATransactionFailBeforeAnySql");
    control(
        "ator real, do contexto e nunca por parâmetro",
        "audit.AuditActorIT#actorComesFromTheContextAndIsRecorded",
        "audit.AuditActorIT#appendWithoutActorFailsBeforeAnySqlAndWritesNothing",
        "audit.AuditApiShapeTest#noPublicMethodOfTheModuleTakesTheActorOrOnBehalfOf");
    control(
        "operador conferido antes de ser o ator da ferramenta de operação",
        "ops.cli.OperationToolIdentityIT"
            + "#everyCommandRefusesEveryBadIdentityTheSameWayAndWritesNothing",
        "ops.cli.OperationToolIdentityIT"
            + "#operatorDeactivatedBetweenRunsStopsCountingInTheNextRunOfTheSameProcess",
        "ArchitectureTest"
            + "#opsToolDeclaringAnActorOrAppendingOutsideTheOperatorIdentityIsRejected");
    control(
        "cabeça conferida antes de trocar de escopo na mesma transação",
        "ops.cli.ScopeSwitchTrailIT#failedHeadCheckInsideTheSwitchUndoesTheWholeTransaction",
        "ops.cli.ScopeSwitchTrailIT"
            + "#eventInProductionThenInSandboxThenInProductionCommitsThreeChainedEvents");
    control(
        "catálogo de tipos e campos",
        "audit.AuditPayloadTest#personalCanaryIsRefusedInEveryFieldOfEveryType",
        "audit.AuditPayloadTest#unknownTypeIsRefusedEvenWithAnEmptyPayload");
    control(
        "encadeamento dos eventos",
        "audit.verify.ChainVerifierTest#forgedEventThatPointsRightAtThePreviousBreaksAtTheNext",
        "audit.AuditAppendConcurrencyIT#fiftyConcurrentAppendsInTheSameScopeProduceAContiguousChain");
    control(
        "tenant e ambiente no hash do evento",
        "audit.AuditTenantBindingIT#sameContentInTwoAccountsHasDifferentHashes",
        "audit.AuditTenantBindingIT#sameContentInTwoEnvironmentsHasDifferentHashes",
        "audit.AuditTenantBindingIT#scopeMovedToAnotherAccountNoLongerRecalculates",
        "audit.verify.ChainVerifierIT"
            + "#scopeOfTheAccountCredentialMovedToAnotherAccountFailsByTheAccountAlone");
    control(
        "evento de destruição na transação da lápide",
        "audit.KeyDestroyedEventIT#crashInsideTheTransactionUndoesTheTombstoneAndTheEvent",
        "audit.KeyDestroyedEventIT#crashAfterStepTwoKeepsTheTombstoneAndTheEventTogether");

    // Âncora
    control(
        "raiz com todas as folhas",
        "audit.verify.CheckpointVerifierTest#oneLeafLessWithValidProofsFailsOnTheRootAndTheCount",
        "audit.verify.CheckpointVerifierIT#scopeDeletedEntirelyFailsEvenWhenTheCallerAsksOnlyForTheRemainingScopes");
    control(
        "genTime: tolerância e ordem",
        "audit.verify.GenTimeRulesTest#stampMoreThanTheToleranceBeforeOrAfterTheCheckpointFails",
        "audit.verify.GenTimeRulesTest#genTimeBeforeThePreviousFailsOutOfOrder",
        REWRITTEN + "lastCheckpointStampedBeforeThePreviousFailsInBothModes");
    control(
        "escrita condicional na WORM",
        "audit.anchor.AnchorRaceIT"
            + "#twoRoundsRacingForTheSameIdWriteOnceAndTheLoserGoesOnFromTheWorm",
        "audit.anchor.AnchorWormRestoreIT#deletedTailHaltsAndTheConditionalWriteRefusesTheFreeId");
    control(
        "parada persistente do job",
        "audit.anchor.AnchorHaltIT#restoredLeafMismatchStopsTheFollowingThreeRounds",
        "audit.anchor.AnchorHaltIT#haltHoldsForAnotherInstanceAndAfterARestart");
    control(
        "ambiente no cabeçalho do checkpoint",
        CROSSED + "hashOfTheSameHeaderInTheOtherEnvironmentFailsOnTheHashAlone",
        CROSSED + "rowAndObjectOfTheOtherEnvironmentFailOnTheHashThePreviousAndTheStamp");
    control(
        "comparação com a WORM nos dois sentidos",
        "audit.anchor.WormVerificationIT#lastRowDeletedAndThenTheSecondFailWithMissingInDatabase",
        "audit.anchor.WormVerificationIT#emptyWormWithTheRowsInTheDatabaseFailsWithMissingInWormOnEveryId",
        REWRITTEN + "lastCheckpointRestampedFourMinutesLaterDiffersFromTheWorm",
        REWRITTEN + "lastCheckpointDeletedWithItsEventAlteredIsMissingInTheDatabase");
    control(
        "uma versão por chave da WORM",
        "audit.anchor.WormVerificationIT"
            + "#secondVersionOfAKeyWithTheRowEqualToTheFirstFailsWithExtraVersion",
        REWRITTEN + "rowEqualToTheSecondVersionOfTheKeyFailsOnBothCounts");
    control(
        "modo compliance e retenção da WORM",
        "audit.anchor.WormComplianceIT#oneBucketOutOfComplianceRefusesTheStartAndNamesItsEnvironment",
        "audit.anchor.WormComplianceIT"
            + "#versionOutOfComplianceFailsTheFullVerificationAndAlertsTheDailyConference");
    control(
        "marca da conferência diária antes da primeira divergência",
        "audit.anchor.AnchorDailyConferenceIT#markStopsBeforeARowWithAHighIdAndNoKey",
        "audit.anchor.AnchorDailyConferenceIT"
            + "#theSameInstanceStopsTheMarkInTheMiddleOfTheNewCheckpoints",
        "audit.anchor.AnchorDailyConferenceIT"
            + "#anInstanceThatStartsOverStopsTheMarkBeforeTheFirstDivergence");
    control(
        "lápide lida antes da gravação na WORM",
        "privacy.DestructionVerifierIT#destroyingTheSameKeyTwiceWritesOneTombstoneVersion",
        "privacy.DestructionVerifierIT"
            + "#retryingADestructionWhoseWriteTimedOutAfterBeingAppliedWritesOneVersion",
        "privacy.DestructionVerifierIT#aFailedListingNeverWritesTheTombstone");
    control(
        "recusa de subida do worker fora da configuração automática",
        "audit.anchor.WormComplianceIT#excludingAnAutoConfigurationDoesNotTurnOffTheRefusal",
        "audit.anchor.WormComplianceIT#turningOffTheScheduledJobsDoesNotTurnOffTheRefusal",
        "audit.anchor.WormComplianceIT#theRefusalIsNotAnAutoConfiguration");

    // Cenários
    scenario(
        "o primeiro registro inválido é apontado",
        "audit.verify.ChainVerifierIT"
            + "#administratorAttackWithoutRecalculationPointsAtTheFirstInvalidEvent",
        "audit.AuditAppendConcurrencyIT#fiftyConcurrentAppendsInTheSameScopeProduceAContiguousChain");
    scenario(
        "trilha reescrita com carimbo novo da mesma TSA",
        REWRITTEN + "lastCheckpointRestampedThreeDaysLaterDiffersFromTheWorm",
        REWRITTEN + "lastCheckpointRestampedFourMinutesLaterDiffersFromTheWorm",
        REWRITTEN + "middleCheckpointReplacedAndTheNextRestampedDifferFromTheWorm",
        "audit.verify.CheckpointVerifierIT#restampedCheckpointThreeDaysLaterPassesInThisMode");
    scenario(
        "últimos checkpoints apagados e cauda ancorada de novo",
        REWRITTEN + "lastCheckpointDeletedWithItsEventAlteredIsMissingInTheDatabase",
        REWRITTEN + "deletedTailHaltsTheJobAndEveryDeletedKeyIsMissingInTheDatabase",
        REWRITTEN + "tailAnchoredAgainWithoutReadingTheWormReusesAnIdThatDiffers");
    scenario(
        "segunda versão de uma chave da WORM",
        "audit.anchor.WormVerificationIT#chainRewrittenAndCheckpointsRestampedAsSecondVersionsFail",
        REWRITTEN + "rowEqualToTheSecondVersionOfTheKeyFailsOnBothCounts");
    scenario(
        "checkpoint fora de ordem",
        "audit.anchor.WormVerificationIT#keyOutOfSequenceWrittenOutsideTheJobFailsWithKeyMissing",
        "audit.verify.CheckpointVerifierIT#previousCheckpointAlteredAfterTheNextWasStampedBreaksTheNext",
        "audit.verify.CheckpointVerifierIT"
            + "#lastCheckpointRedoneTenMinutesBeforeThePreviousGenTimeFailsOutOfOrder",
        "audit.verify.CheckpointVerifierIT#alteredPreviousCheckpointHashFailsTheChain",
        REWRITTEN + "lastCheckpointStampedBeforeThePreviousFailsInBothModes");
    scenario(
        "nenhum campo pessoal em claro",
        PERSONAL + "noPersonalValueReachesTheTrailTheWormTheLogOrTheMetrics",
        PERSONAL + "everyPersonalFieldInTheTrailIsAnHmac",
        PERSONAL + "aValuePlantedInAnySourceIsFound",
        PERSONAL + "wormObjectsCarryTheEnvironmentAndOpaqueScopesAndNoOtherTenantData",
        PERSONAL + "namesAndExternalReferencesOfTheTenantReachNoSource",
        "audit.AuditCatalogIT#trailTablesHaveNoCanaryInAnyForm");
    scenario(
        "força bruta sem a chave",
        PERSONAL + "bruteForceFindsEveryValueBeforeTheDestructionAndNoneAfter",
        "privacy.crypto.BruteForceIT"
            + "#bruteForceFindsTheValuesBeforeTheDestructionAndNothingAfter");
    scenario(
        "restauração depois do expurgo",
        "audit.RunbookRestoreIT"
            + "#mainRestoredAloneStaysIrreversibleAndGetsTheTombstoneAndTheEventBack",
        "audit.RunbookRestoreIT"
            + "#runbookOverACombinedRestoreDeletesTheKeyAgainAndTheVerifierPasses",
        "audit.RunbookRestoreIT" + "#runbookAfterACrashRightAfterTheWormCompletesTheThreeSources",
        "privacy.DestructionRestoreIT"
            + "#combinedRestoreBringsTheKeyBackAndOnlyTheWormTombstoneRemovesItAgain");
    scenario(
        "evento de destruição ausente ou forjado",
        "audit.DestructionVerifierEventIT#eventDeletedByTheAdministratorIsASeqGapAndFailsItemThree",
        "audit.DestructionVerifierEventIT#tombstoneWithoutEventFailsOnlyWithItemThree",
        "audit.DestructionVerifierEventIT#eventWithoutTombstoneFailsOnlyWithItemThree",
        "audit.verify.ChainVerifierIT"
            + "#administratorAttackWithoutRecalculationPointsAtTheFirstInvalidEvent");
    scenario(
        "cruzamento entre contas e ambientes",
        "privacy.crypto.TrailHmacTest"
            + "#sameValueGivesDifferentHmacsInDifferentAccountsAndEnvironments",
        "privacy.KeyServiceIT#accountChangedOnTheRowItselfDoesNotOpen",
        "privacy.crypto.CryptoKeystoreIT"
            + "#keystoreRowCopiedToAnotherAccountDoesNotUnwrapForAnyOperation",
        "privacy.crypto.CryptoKeystoreIT"
            + "#keystoreRowMovedToTheOtherEnvironmentDoesNotUnwrapForAnyOperation",
        "audit.verify.ChainVerifierIT"
            + "#scopeOfTheAccountCredentialMovedToAnotherAccountFailsByTheAccountAlone",
        CROSSED + "objectUnderTheKeyOfTheOtherEnvironmentDiffersFromTheRow",
        CROSSED + "rowAndObjectOfTheOtherEnvironmentFailOnTheHashThePreviousAndTheStamp",
        CROSSED + "objectOfTheOtherEnvironmentInTheNextKeyHaltsTheJob");
    scenario(
        "limites aceitos",
        "audit.AuditProofLimitsIT#anInventedEventAfterTheLastCheckpointIsAnchoredByTheNext",
        "audit.AuditProofLimitsIT#aStoppedWorkerLeavesAGapAndAnAlertAndIsNotPrevented");
  }

  private static void control(String name, String... tests) {
    assertThat(CONTROLS.put(name, List.of(tests))).isNull();
  }

  private static void scenario(String name, String... tests) {
    assertThat(SCENARIOS.put(name, List.of(tests))).isNull();
  }

  @Test
  void everyControlHasATestThatRuns() {
    assertThat(problems(CONTROLS)).isEmpty();
    assertThat(CONTROLS).hasSize(31);
  }

  @Test
  void everyScenarioOfTheProofHasATestThatRuns() {
    assertThat(problems(SCENARIOS)).isEmpty();
    assertThat(SCENARIOS).hasSize(11);
  }

  /** Controle da conferência: cada forma de linha morta aparece. */
  @Test
  void aMissingRenamedOrDisabledTestIsReported() {
    String here = "audit.ProofCoverageTest";
    Map<String, List<String>> rows = new LinkedHashMap<>();
    rows.put("sem teste", List.of());
    rows.put("classe", List.of("audit.NoSuchIT#anything"));
    rows.put("método", List.of(here + "#noSuchTest"));
    rows.put("não é teste", List.of(here + "#problems"));
    rows.put("desligado", List.of(here + "$SwitchedOff#never"));
    rows.put("desligado por condição", List.of(here + "$SwitchedOff#conditional"));
    rows.put("classe desligada", List.of(here + "$SwitchedOffClass#never"));
    rows.put("viva", List.of(here + "#everyControlHasATestThatRuns"));

    assertThat(problems(rows))
        .containsExactly(
            "sem teste: no test",
            "classe: class not found: audit.NoSuchIT#anything",
            "método: method not found: " + here + "#noSuchTest",
            "não é teste: not a test: " + here + "#problems",
            "desligado: switched off: " + here + "$SwitchedOff#never",
            "desligado por condição: switched off: " + here + "$SwitchedOff#conditional",
            "classe desligada: switched off: " + here + "$SwitchedOffClass#never");
  }

  private static List<String> problems(Map<String, List<String>> rows) {
    List<String> problems = new ArrayList<>();
    rows.forEach((name, tests) -> {
      if (tests.isEmpty()) {
        problems.add(name + ": no test");
      }
      for (String test : tests) {
        String problem = problem(test);
        if (problem != null) {
          problems.add(name + ": " + problem + ": " + test);
        }
      }
    });
    return problems;
  }

  /** Por que a referência não serve, ou nulo se o teste existe e roda. */
  static @Nullable String problem(String reference) {
    String[] parts = reference.split("#", 2);
    Class<?> type;
    try {
      type = Class.forName(ROOT + parts[0], false, ProofCoverageTest.class.getClassLoader());
    } catch (ClassNotFoundException e) {
      return "class not found";
    }
    List<Method> methods =
        Arrays.stream(type.getDeclaredMethods())
            .filter(method -> method.getName().equals(parts[1]) && !method.isSynthetic())
            .toList();
    if (methods.isEmpty()) {
      return "method not found";
    }
    if (methods.stream().noneMatch(m -> AnnotationSupport.isAnnotated(m, Testable.class))) {
      return "not a test";
    }
    List<AnnotatedElement> elements = new ArrayList<>(methods);
    for (Class<?> c = type; c != null; c = c.getEnclosingClass()) {
      elements.add(c);
    }
    return elements.stream().anyMatch(ProofCoverageTest::switchedOff) ? "switched off" : null;
  }

  private static boolean switchedOff(AnnotatedElement element) {
    return Arrays.stream(element.getAnnotations())
        .map(Annotation::annotationType)
        .anyMatch(type ->
            type == Disabled.class || type.getPackage().equals(DisabledOnOs.class.getPackage()));
  }

  /** Iscas da conferência: nenhuma roda. */
  static class SwitchedOff {
    @Test
    @Disabled("isca")
    void never() {}

    @Test
    @DisabledOnOs(OS.OTHER)
    void conditional() {}
  }

  @Disabled("isca")
  static class SwitchedOffClass {
    @Test
    void never() {}
  }
}
