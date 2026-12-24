package io.github.okeimind;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import io.github.okeimind.shared.PublicRouteLimit;
import io.github.okeimind.shared.PublicRouteLimitExempt;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;

/**
 * Regra de build: todo método de rota dos controllers da página de assinatura ({@code signing.web})
 * e do validador ({@code validator.web}) declara a sua classe de limite por endereço com {@link
 * PublicRouteLimit}, ou fica isento com {@link PublicRouteLimitExempt} e o motivo em texto. As duas
 * juntas também falham. A anotação é lida como o filtro do limite a lê.
 */
class PublicRouteRateLimitRuleTest {

  private static final String ROOT = "io.github.okeimind";
  private static final String FIXTURES = "archfixtures.publicroute";

  static final String DESCRIPTION =
      "declare @PublicRouteLimit, or @PublicRouteLimitExempt with its reason, on every handler"
          + " method";

  static ArchRule publicRoutesDeclareTheLimitClass(String root) {
    return classes()
        .that()
        .resideInAnyPackage(root + ".signing..web..", root + ".validator..web..")
        .and(DescribedPredicate.describe("are controllers", ControllerMappings::isController))
        .should(
            new ArchCondition<JavaClass>(DESCRIPTION) {
              @Override
              public void check(JavaClass controller, ConditionEvents events) {
                for (JavaMethod method : controller.getAllMethods()) {
                  if (ControllerMappings.isHandler(method)) {
                    violation(method.reflect())
                        .ifPresent(text ->
                            events.add(
                                SimpleConditionEvent.violated(
                                    method, method.getFullName() + " " + text)));
                  }
                }
              }
            });
  }

  private static Optional<String> violation(Method method) {
    boolean limited =
        AnnotatedElementUtils.findMergedAnnotation(method, PublicRouteLimit.class) != null;
    PublicRouteLimitExempt exemption =
        AnnotatedElementUtils.findMergedAnnotation(method, PublicRouteLimitExempt.class);
    if (limited && exemption != null) {
      return Optional.of("declares both @PublicRouteLimit and @PublicRouteLimitExempt");
    }
    if (limited) {
      return Optional.empty();
    }
    if (exemption == null) {
      return Optional.of("has neither @PublicRouteLimit nor @PublicRouteLimitExempt");
    }
    return exemption.reason().isBlank()
        ? Optional.of("is @PublicRouteLimitExempt without a reason")
        : Optional.empty();
  }

  @Test
  void productionPublicRoutesDeclareTheLimitClass() {
    publicRoutesDeclareTheLimitClass(ROOT)
        .allowEmptyShould(true)
        .check(
            new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(ROOT + ".signing", ROOT + ".validator"));
  }

  @Test
  void publicRouteWithoutTheLimitClassIsRejected() {
    String signing = FIXTURES + ".signing.web.SigningPageController.";
    List<String> violations =
        List.of(
            signing + "forgotten() has neither @PublicRouteLimit nor @PublicRouteLimitExempt",
            signing + "withoutReason() is @PublicRouteLimitExempt without a reason",
            signing + "both() declares both @PublicRouteLimit and @PublicRouteLimitExempt",
            FIXTURES
                + ".validator.web.ValidatorController.byFile() has neither @PublicRouteLimit nor"
                + " @PublicRouteLimitExempt");

    assertThatThrownBy(() ->
            publicRoutesDeclareTheLimitClass(FIXTURES)
                .check(new ClassFileImporter().importPackages(FIXTURES)))
        .isInstanceOf(AssertionError.class)
        .satisfies(error ->
            assertThat(error.getMessage())
                .contains("was violated (" + violations.size() + " times)")
                .contains(violations)
                .doesNotContain("exchange()", "page()", "helper()", "byCode()", "Envelope"));
  }
}
