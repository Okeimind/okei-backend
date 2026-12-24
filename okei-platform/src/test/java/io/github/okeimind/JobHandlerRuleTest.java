package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.PhasedJobHandler;
import io.github.okeimind.ops.TypedJobHandler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tratador de job não suspende a transação do job: nem ele, nem uma classe que ele alcança, nem a
 * implementação de uma interface injetada. O código de produção é conferido pela mesma regra no
 * {@link ArchitectureTest}; aqui ficam as iscas de {@code archfixtures.jobhandler}.
 */
class JobHandlerRuleTest {

  private static final String BAITS = "archfixtures.jobhandler";
  private static String violations;

  @BeforeAll
  static void checkTheBaits() {
    JavaClasses baits = new ClassFileImporter().importPackages(BAITS);
    ArchRule rule = ArchitectureTest.jobHandlersDoNotSuspendTheTransaction(BAITS);
    assertThatThrownBy(() -> rule.check(baits))
        .isInstanceOf(AssertionError.class)
        .satisfies(error -> violations = error.getMessage());
  }

  /** O caminho citado na violação, da origem até a classe que suspende. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Class <archfixtures.jobhandler.sealing.DirectSuspensionHandler>: ",
        "Class <archfixtures.jobhandler.sealing.TemplateSuspensionHandler>: ",
        "Class <archfixtures.jobhandler.sealing.DefinitionSuspensionHandler>: ",
        "Class <archfixtures.jobhandler.sealing.TwoHopSuspensionHandler>"
            + " via <archfixtures.jobhandler.sealing.internal.SealSteps>"
            + " via <archfixtures.jobhandler.sealing.internal.SuspendedCaller>: ",
        "Class <archfixtures.jobhandler.privacy.InjectedSuspensionHandler>"
            + " via <archfixtures.jobhandler.privacy.KeyRemoval>"
            + " via <archfixtures.jobhandler.privacy.internal.SuspendedKeyRemoval>: "
      })
  void handlerThatSuspendsTheTransactionIsRejected(String violation) {
    assertThat(violations).contains(violation);
  }

  /** Uma forma por isca: tirar da regra o que cobre uma delas deixa o caso dela vermelho. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "AliasAtUse",
        "AliasDefault",
        "InterfaceDefaultMethod",
        "ConcreteInjected",
        "OwnDefinition",
        "NamedPropagation",
        "ConstantInCode",
        "SetterReference",
        "ConstructorReference"
      })
  void everyFormOfSuspensionIsRejected(String form) {
    assertThat(violations).contains("Class <" + BAITS + ".sealing.SuspensionForms$" + form + ">");
  }

  /** O tratador que suspende é recusado, e o que divide a base com ele passa. */
  @Test
  void handlerDoesNotAnswerForAnotherOneWithTheSameBase() {
    assertThat(violations)
        .contains("Class <" + BAITS + ".privacy.SuspendedSibling>")
        .doesNotContain("Class <" + BAITS + ".privacy.SharedHandlerBase$Compliant>");
  }

  @Test
  void phasedHandlerAndSuspensionOutOfReachOfAHandlerAreAccepted() {
    assertThat(violations)
        .doesNotContain("Class <" + BAITS + ".privacy.PhasedHandler>")
        .doesNotContain(BAITS + ".privacy.StandaloneSuspension");
  }

  /** O nome que a regra procura é o da interface real, e as duas interfaces de modo a estendem. */
  @Test
  void ruleNamesTheRealHandlerInterface() {
    assertThat(TypedJobHandler.class.getName()).isEqualTo("io.github.okeimind.ops.TypedJobHandler");
    assertThat(TypedJobHandler.class).isAssignableFrom(JobHandler.class);
    assertThat(TypedJobHandler.class).isAssignableFrom(PhasedJobHandler.class);
  }
}
