package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.PhasedJobHandler;
import io.github.okeimind.privacy.KeyDestruction;
import io.github.okeimind.tenancy.TenantContext;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * O tratador de três fases e o que ele alcança não registram sincronização de transação. O código
 * de produção é conferido pela mesma regra no {@link ArchitectureTest}; aqui ficam as iscas de
 * {@code archfixtures.jobsync}, a lista fixa e um tratador que alcança o contexto de tenant, a
 * trilha e a destruição de chave reais. O {@code @TransactionalEventListener} é recusado em
 * qualquer classe, com as iscas de {@code archfixtures.txlisteners}.
 */
class JobHandlerSynchronizationRuleTest {

  private static final String BAITS = "archfixtures.jobsync";
  private static final String LISTENERS = "archfixtures.txlisteners";
  private static final String FORMS = BAITS + ".sealing.SynchronizationForms$";
  private static final String LISTED = BAITS + ".tenancy.internal.OpenedScopes";
  private static final String OPENED_CONTEXTS =
      "io.github.okeimind.tenancy.internal.OpenedContexts";

  private static JavaClasses baits;
  private static JavaClasses productionWithAHandler;
  private static String violations;

  @BeforeAll
  static void checkTheBaits() {
    baits = new ClassFileImporter().importPackages(BAITS);
    violations = violationsOf(baits, BAITS, Map.of(LISTED, "o callback não faz nada"));
    productionWithAHandler =
        new ClassFileImporter()
            .withImportOption(location ->
                ImportOption.Predefined.DO_NOT_INCLUDE_TESTS.includes(location)
                    || location.contains("JobHandlerSynchronizationRuleTest$ReachingHandler"))
            .importPackages("io.github.okeimind");
  }

  private static String violationsOf(
      JavaClasses classes, String root, Map<String, String> allowed) {
    Throwable thrown =
        catchThrowable(() ->
            ArchitectureTest.phasedHandlersRegisterNoSynchronization(root, allowed).check(classes));
    assertThat(thrown).isInstanceOf(AssertionError.class);
    return thrown.getMessage();
  }

  /** Uma forma por isca: tirar da regra o que cobre uma delas deixa o caso dela vermelho. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "InPrepare",
        "InCall",
        "InApply",
        "InALambda",
        "ByReference",
        "HandsOver",
        "Instantiates",
        "InstantiatesByReference"
      })
  void everyFormInTheHandlerIsRejected(String form) {
    assertThat(violations).contains("Class <" + FORMS + form + ">: ");
  }

  /** O caminho citado na violação, da origem até a classe que registra. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Class <"
            + FORMS
            + "TwoHops>"
            + " via <archfixtures.jobsync.sealing.internal.RecordingSteps>"
            + " via <archfixtures.jobsync.sealing.internal.AfterCommitRecorder>: ",
        "Class <"
            + FORMS
            + "Injected>"
            + " via <archfixtures.jobsync.sealing.Recorder>"
            + " via <archfixtures.jobsync.sealing.internal.InjectedRecorder>: "
      })
  void registrationOutOfTheHandlerIsRejected(String violation) {
    assertThat(violations).contains(violation);
  }

  @Test
  void compliantHandlersAndTheSinglePhaseOneAreAccepted() {
    assertThat(violations)
        .doesNotContain(BAITS + ".privacy.CompliantHandlers")
        .doesNotContain(FORMS + "SinglePhase");
  }

  // Lista fixa

  @Test
  void componentOutOfTheListIsRejectedInTheHandlerThatReachesIt() {
    assertThat(violationsOf(baits, BAITS, Map.of()))
        .contains(
            "Class <"
                + BAITS
                + ".privacy.CompliantHandlers$UsesTheTenantContext>"
                + " via <"
                + BAITS
                + ".tenancy.TenantContext>"
                + " via <"
                + LISTED
                + ">: ");
  }

  /** A entrada cobre a classe e as internas dela, e não outra com o mesmo começo de nome. */
  @Test
  void entryDoesNotCoverAClassWithTheSameNamePrefix() {
    assertThat(violations)
        .contains("Class <" + FORMS + "NamedLikeAnEntry> via <" + LISTED + "Report>: ");
  }

  /** A entrada desculpa a classe, e a busca segue pelo que ela alcança. */
  @Test
  void registrationBehindAnEntryIsRejected() {
    String gateway = BAITS + ".tenancy.internal.ListedGateway";
    String handler = "Class <" + FORMS + "BehindAnEntry> via <" + gateway + ">";

    assertThat(violationsOf(baits, BAITS, Map.of(LISTED, "motivo", gateway, "motivo")))
        .contains(handler + " via <" + BAITS + ".sealing.internal.AfterCommitRecorder>: ")
        .doesNotContain(handler + ": ");
  }

  @Test
  void entryThatRegistersNothingIsRejected() {
    String silent = BAITS + ".sealing.internal.RecordingSteps";
    String missing = BAITS + ".tenancy.internal.Removed";

    assertThat(
            violationsOf(
                baits, BAITS, Map.of(LISTED, "motivo", silent, "motivo", missing, "motivo")))
        .contains("unused entry <" + silent + ">", "unused entry <" + missing + ">")
        .doesNotContain("unused entry <" + LISTED + ">");
  }

  @Test
  void entryWithoutAReasonIsRejected() {
    assertThat(violationsOf(baits, BAITS, Map.of(LISTED, " ")))
        .contains("entry <" + LISTED + "> without a reason");
  }

  // Listener de fase de transação, em qualquer classe

  @ParameterizedTest
  @ValueSource(strings = {"Direct", "InAnotherPhase", "Composed"})
  void transactionalEventListenerIsRejectedInAnyClass(String form) {
    assertThat(violationsOf(ArchitectureTest.noTransactionalEventListener(LISTENERS)))
        .contains("TransactionListeners$" + form + ".on(");
  }

  /** O mesmo listener sem a anotação: a interface, o adaptador e o método de fábrica. */
  @ParameterizedTest
  @ValueSource(strings = {"Implements", "ExtendsTheAdapter", "CreatesTheAdapter", "ForPayload"})
  void transactionalApplicationListenerIsRejectedInAnyClass(String form) {
    assertThat(violationsOf(ArchitectureTest.noTransactionalApplicationListener(LISTENERS)))
        .contains("TransactionListeners$" + form);
  }

  @Test
  void plainEventListenerIsAccepted() {
    assertThat(
            violationsOf(ArchitectureTest.noTransactionalEventListener(LISTENERS))
                + violationsOf(ArchitectureTest.noTransactionalApplicationListener(LISTENERS)))
        .doesNotContain("TransactionListeners$Plain");
  }

  private static String violationsOf(ArchRule rule) {
    JavaClasses listeners = new ClassFileImporter().importPackages(LISTENERS);
    Throwable thrown = catchThrowable(() -> rule.check(listeners));
    assertThat(thrown).isInstanceOf(AssertionError.class);
    return thrown.getMessage();
  }

  /** As três regras rodam sobre o código de produção no {@link ArchitectureTest}. */
  @Test
  void theRulesRunOnTheProductionCode() {
    assertThat(ArchitectureTest.productionRules().map(Named::getName))
        .contains(
            "three-phase handlers without transaction synchronization",
            "no transactional event listener",
            "no transactional application listener");
  }

  // Código de produção, com um tratador que o alcança

  /** A lista de produção, escrita aqui de novo: mudar uma exige mudar a outra. */
  @Test
  void productionListHasOnlyTheTenantContext() {
    assertThat(ArchitectureTest.SYNCHRONIZATIONS_WITH_A_REASON).containsOnlyKeys(OPENED_CONTEXTS);
  }

  @Test
  void handlerThatReachesTheTenantContextTheTrailAndTheKeyDestructionIsAccepted() {
    assertThat(productionWithAHandler.contain(ReachingHandler.class)).isTrue();
    ArchitectureTest.phasedHandlersRegisterNoSynchronization(
            "io.github.okeimind", ArchitectureTest.SYNCHRONIZATIONS_WITH_A_REASON)
        .check(productionWithAHandler);
  }

  @Test
  void withoutTheListTheRealTenantContextIsTheOnlyOneFound() {
    String found = violationsOf(productionWithAHandler, "io.github.okeimind", Map.of());

    assertThat(found.lines().filter(line -> line.contains("Class <")))
        .isNotEmpty()
        .allMatch(line -> line.contains("ReachingHandler>"))
        .allMatch(line -> line.contains(" via <" + OPENED_CONTEXTS));
  }

  /** Entradas da lista de produção também são conferidas contra o código. */
  @Test
  void productionEntryWithoutUseIsRejected() {
    Map<String, String> grown = new HashMap<>(ArchitectureTest.SYNCHRONIZATIONS_WITH_A_REASON);
    grown.put("io.github.okeimind.privacy.KeyDestruction", "motivo");

    assertThatThrownBy(() ->
            ArchitectureTest.phasedHandlersRegisterNoSynchronization("io.github.okeimind", grown)
                .check(productionWithAHandler))
        .hasMessageContaining("unused entry <io.github.okeimind.privacy.KeyDestruction>");
  }

  /** Tratador de teste que alcança, pelas interfaces reais, o que um de verdade alcança. */
  static final class ReachingHandler implements PhasedJobHandler<String, String> {

    private final TenantContext tenants;
    private final AuditTrail trail;
    private final KeyDestruction destruction;

    ReachingHandler(TenantContext tenants, AuditTrail trail, KeyDestruction destruction) {
      this.tenants = tenants;
      this.trail = trail;
      this.destruction = destruction;
    }

    @Override
    public String type() {
      return "test.reaching";
    }

    @Override
    public EphemeralValue<String> prepare(Job job) {
      return EphemeralValue.of(tenants.toString());
    }

    @Override
    public String call(Job job, EphemeralValue<String> value) {
      return destruction.toString();
    }

    @Override
    public void apply(Job job, EphemeralValue<String> value, String result) {
      trail.toString();
    }

    @Override
    public Duration callDeadline() {
      return Duration.ofSeconds(1);
    }

    @Override
    public Duration applyDeadline() {
      return Duration.ofSeconds(1);
    }
  }
}
