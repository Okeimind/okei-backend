package io.github.okeimind;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaParameter;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Regra de build: todo parâmetro {@code @RequestBody} de método de controller leva {@code @Valid}
 * ou {@code @Validated}. Sem uma das duas, o Spring MVC lê o corpo e não aplica as restrições do
 * DTO, e o campo inválido entra calado. Vale para todo controller, em qualquer caminho.
 */
class ValidRequestBodyRuleTest {

  private static final String ROOT = "io.github.okeimind";
  private static final String FIXTURES = "archfixtures.validbody";

  private static final String REQUEST_BODY = "org.springframework.web.bind.annotation.RequestBody";
  private static final String VALID = "jakarta.validation.Valid";
  private static final String VALIDATED = "org.springframework.validation.annotation.Validated";

  static final String DESCRIPTION =
      "validate every @RequestBody parameter of a controller method with @Valid or @Validated";

  private static JavaClasses production;

  @BeforeAll
  static void importProductionClasses() {
    production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .withImportOption(location -> !location.contains("/io/github/okeimind/devtools/"))
            .importPackages(ROOT);
  }

  static ArchRule requestBodiesAreValidated(String root) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .and(DescribedPredicate.describe("are controllers", ControllerMappings::isController))
        .should(
            new ArchCondition<JavaClass>(DESCRIPTION) {
              @Override
              public void check(JavaClass controller, ConditionEvents events) {
                for (JavaMethod method : controller.getAllMethods()) {
                  for (JavaParameter parameter : method.getParameters()) {
                    if (parameter.isAnnotatedWith(REQUEST_BODY) && !validated(parameter)) {
                      events.add(
                          SimpleConditionEvent.violated(
                              method,
                              method.getFullName()
                                  + " reads parameter "
                                  + parameter.getIndex()
                                  + " with @RequestBody without @Valid or @Validated"));
                    }
                  }
                }
              }
            });
  }

  private static boolean validated(JavaParameter parameter) {
    return parameter.isAnnotatedWith(VALID)
        || parameter.isAnnotatedWith(VALIDATED)
        || parameter.isMetaAnnotatedWith(VALIDATED);
  }

  @Test
  void productionControllersValidateEveryRequestBody() {
    assertThat(production.stream().filter(ControllerMappings::isController)).isNotEmpty();

    requestBodiesAreValidated(ROOT).check(production);
  }

  @Test
  void requestBodyWithoutValidIsRejected() {
    String base = FIXTURES + ".api.";
    JavaClasses fixtures = new ClassFileImporter().importPackages(FIXTURES);

    assertThatThrownBy(() -> requestBodiesAreValidated(FIXTURES).check(fixtures))
        .isInstanceOf(AssertionError.class)
        .satisfies(error -> {
          String message = error.getMessage();
          assertThat(message)
              .contains("Rule 'classes that reside in a package '" + FIXTURES + "..'")
              .contains("should " + DESCRIPTION + "' was violated (4 times)")
              .contains(
                  base
                      + "DraftController.rename("
                      + base
                      + "DraftController$Draft) reads"
                      + " parameter 0",
                  base + "DraftController.importDraft(",
                  base + "DraftController.batch(java.lang.String, java.util.Map) reads parameter 1",
                  base + "PageController.answer(")
              .doesNotContain(base + "DraftController.create(")
              .doesNotContain(base + "DraftController.replace(")
              .doesNotContain(base + "DraftController.archive(")
              .doesNotContain(base + "DraftReader");
        });
  }

  /**
   * Controllers de teste com corpo validado cumprem a regra: o do teste de contexto da validação, o
   * da idempotência ({@code @Valid}) e o do kernel ({@code @Validated}).
   */
  @Test
  void testControllersWithValidatedBodiesFollowTheRule() {
    JavaClasses tests =
        new ClassFileImporter()
            .importPackages(ROOT + ".api.validation", ROOT + ".idempotency", ROOT + ".shared");
    assertThat(tests.contain(ROOT + ".api.validation.BeanValidationTestController")).isTrue();
    assertThat(tests.contain(ROOT + ".idempotency.IdempotencyTestController")).isTrue();
    assertThat(tests.contain(ROOT + ".shared.KernelTestController")).isTrue();

    requestBodiesAreValidated(ROOT).check(tests);
  }
}
