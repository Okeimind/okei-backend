package io.github.okeimind;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import jakarta.validation.Valid;
import jakarta.validation.groups.Default;
import java.lang.annotation.Annotation;
import java.lang.reflect.Parameter;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestPart;

/**
 * Regra de build: todo corpo lido por método de controller passa pela Bean Validation do grupo
 * padrão. O parâmetro {@code @RequestBody}, {@code @RequestPart} ou {@code @ModelAttribute} leva
 * {@code @Valid} ou {@code @Validated} (direto ou por anotação composta), e o {@code @Validated}
 * com grupos inclui o {@code Default} (ou um grupo que o estende): sem isso o Spring MVC lê o corpo
 * e não aplica as restrições do DTO, e o campo inválido entra calado. O método de rota não lê o
 * corpo por {@code HttpEntity} nem {@code RequestEntity}, que o Spring MVC não valida. Vale para
 * todo controller, em qualquer caminho.
 */
class ValidRequestBodyRuleTest {

  private static final String ROOT = "io.github.okeimind";
  private static final String FIXTURES = "archfixtures.validbody";

  /** Anotações de parâmetro que ligam o corpo, ou parte dele, a um objeto. */
  private static final List<Class<? extends Annotation>> BODY_BINDINGS =
      List.of(RequestBody.class, RequestPart.class, ModelAttribute.class);

  static final String DESCRIPTION =
      "validate every body parameter of a controller method (@RequestBody, @RequestPart,"
          + " @ModelAttribute) with @Valid or @Validated in the default group, and read no body"
          + " through HttpEntity";

  private static JavaClasses production;

  @BeforeAll
  static void importProductionClasses() {
    production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .withImportOption(location -> !location.contains("/io/github/okeimind/devtools/"))
            .withImportOption(new SealSignerArtifact())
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
                  boolean handler = ControllerMappings.isHandler(method);
                  for (Parameter parameter : method.reflect().getParameters()) {
                    problem(parameter, handler)
                        .map(text -> method.getFullName() + " reads parameter " + text)
                        .ifPresent(text -> events.add(SimpleConditionEvent.violated(method, text)));
                  }
                }
              }
            });
  }

  /** Problema do parâmetro, já com o índice no começo do texto, ou vazio. */
  private static Optional<String> problem(Parameter parameter, boolean handler) {
    String position = indexOf(parameter) + " ";
    if (handler && HttpEntity.class.isAssignableFrom(parameter.getType())) {
      return Optional.of(
          position
              + "as "
              + parameter.getType().getSimpleName()
              + ", which the Spring MVC does not validate; use @Valid @RequestBody");
    }
    for (Class<? extends Annotation> binding : BODY_BINDINGS) {
      if (parameter.getAnnotation(binding) == null) {
        continue;
      }
      String name = "@" + binding.getSimpleName();
      Validated validated = AnnotatedElementUtils.findMergedAnnotation(parameter, Validated.class);
      if (validated != null && !includesTheDefaultGroup(validated.value())) {
        return Optional.of(
            position + "with " + name + " validated by groups that leave out the default group");
      }
      if (validated == null && parameter.getAnnotation(Valid.class) == null) {
        return Optional.of(position + "with " + name + " without @Valid or @Validated");
      }
    }
    return Optional.empty();
  }

  /** Sem grupo, o {@code @Validated} usa o {@code Default}. */
  private static boolean includesTheDefaultGroup(Class<?>[] groups) {
    return groups.length == 0
        || Arrays.stream(groups).anyMatch(group -> Default.class.isAssignableFrom(group));
  }

  private static int indexOf(Parameter parameter) {
    Parameter[] all = parameter.getDeclaringExecutable().getParameters();
    for (int index = 0; index < all.length; index++) {
      if (all[index].equals(parameter)) {
        return index;
      }
    }
    throw new IllegalStateException("parameter not found in its own method");
  }

  @Test
  void productionControllersValidateEveryRequestBody() {
    assertThat(production.stream().filter(ControllerMappings::isController)).isNotEmpty();

    requestBodiesAreValidated(ROOT).check(production);
  }

  @Test
  void requestBodyWithoutValidIsRejected() {
    String base = FIXTURES + ".api.";
    String entities = base + "EntityController.";
    JavaClasses fixtures = new ClassFileImporter().importPackages(FIXTURES);

    assertThatThrownBy(() -> requestBodiesAreValidated(FIXTURES).check(fixtures))
        .isInstanceOf(AssertionError.class)
        .satisfies(error -> {
          String message = error.getMessage();
          assertThat(message)
              .contains("Rule 'classes that reside in a package '" + FIXTURES + "..'")
              .contains("should " + DESCRIPTION + "' was violated (9 times)")
              .contains(
                  base
                      + "DraftController.rename("
                      + base
                      + "DraftController$Draft) reads"
                      + " parameter 0",
                  base + "DraftController.importDraft(",
                  base + "DraftController.batch(java.lang.String, java.util.Map) reads parameter 1",
                  base + "PageController.answer(")
              .contains(
                  entities
                      + "entity(org.springframework.http.HttpEntity) reads parameter 0 as"
                      + " HttpEntity",
                  entities
                      + "requestEntity(org.springframework.http.RequestEntity) reads parameter 0"
                      + " as RequestEntity",
                  entities
                      + "grouped("
                      + base
                      + "DraftController$Draft) reads parameter 0 with"
                      + " @RequestBody validated by groups that leave out the default group",
                  entities
                      + "part("
                      + base
                      + "DraftController$Draft) reads parameter 0 with"
                      + " @RequestPart without @Valid or @Validated",
                  entities
                      + "model("
                      + base
                      + "DraftController$Draft) reads parameter 0 with"
                      + " @ModelAttribute without @Valid or @Validated")
              .doesNotContain(entities + "groupedWithDefault(")
              .doesNotContain(entities + "extended(")
              .doesNotContain(entities + "composed(")
              .doesNotContain(entities + "validPart(")
              .doesNotContain(entities + "validModel(")
              .doesNotContain(entities + "describe(")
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
