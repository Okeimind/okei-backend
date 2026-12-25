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
import io.github.okeimind.idempotency.IdempotencyExempt;
import io.github.okeimind.idempotency.Idempotent;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Regra de build: todo método de controller que aceita {@code POST} sob {@code /v1/**} declara
 * {@link Idempotent}, que diz que a rota aceita o {@code Idempotency-Key}. A chave continua
 * opcional em cada requisição; a regra prende a declaração da rota. O {@code POST} sem efeito
 * colateral passa só com {@link IdempotencyExempt}, com o motivo em texto, e com uma entrada em
 * {@link #EXEMPT_POSTS} com o mesmo motivo.
 *
 * <p>O mapeamento é lido pelo {@link ControllerMappings}, como o Spring MVC o lê: aceita {@code
 * POST} o método com {@code PostMapping} ou {@code PostExchange}, com {@code RequestMapping} ou
 * {@code HttpExchange} que declara {@code POST} (no método ou na classe) e com um deles sem método
 * nenhum, que o Spring MVC liga a todos, também por anotação composta e por estereótipo de classe.
 * O {@link IdempotentPostRoutesTest} cobra o mesmo das rotas que a aplicação registrou.
 */
class IdempotentPostRuleTest {

  private static final String ROOT = "io.github.okeimind";
  private static final String FIXTURES = "archfixtures.idempotentpost";

  /**
   * {@code POST} isentos do código de produção: nome completo do método e o motivo anotado. Lista
   * fixa; um isento novo entra aqui no mesmo commit, para a isenção passar por revisão.
   */
  static final Map<String, String> EXEMPT_POSTS = Map.of();

  static final String DESCRIPTION =
      "declare @Idempotent, or a listed @IdempotencyExempt with its reason, on every handler"
          + " method that accepts POST under /v1";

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

  static ArchRule postsUnderV1DeclareIdempotency(String root, Map<String, String> exempt) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .and(DescribedPredicate.describe("are controllers", ControllerMappings::isController))
        .should(
            new ArchCondition<JavaClass>(DESCRIPTION) {
              @Override
              public void check(JavaClass controller, ConditionEvents events) {
                for (JavaMethod method : controller.getAllMethods()) {
                  if (!ControllerMappings.isHandler(method)
                      || !ControllerMappings.acceptsPost(controller, method)
                      || !ControllerMappings.underV1(controller, method)) {
                    continue;
                  }
                  violation(method.reflect(), exempt)
                      .ifPresent(text ->
                          events.add(
                              SimpleConditionEvent.violated(
                                  method, method.getFullName() + " " + text)));
                }
              }
            });
  }

  /**
   * Problema da declaração de idempotência do método de rota, ou vazio quando ele cumpre a regra.
   * As anotações são lidas no próprio método, como o interceptor da idempotência as lê.
   */
  static Optional<String> violation(Method method, Map<String, String> exempt) {
    boolean idempotent = method.getAnnotation(Idempotent.class) != null;
    IdempotencyExempt exemption = method.getAnnotation(IdempotencyExempt.class);
    if (idempotent && exemption != null) {
      return Optional.of("declares both @Idempotent and @IdempotencyExempt");
    }
    if (idempotent) {
      return Optional.empty();
    }
    if (exemption == null) {
      return Optional.of("accepts POST under /v1 without @Idempotent or @IdempotencyExempt");
    }
    if (exemption.reason().isBlank()) {
      return Optional.of("is @IdempotencyExempt without a reason");
    }
    String listed = exempt.get(fullName(method));
    if (listed == null) {
      return Optional.of("is @IdempotencyExempt but missing from the list of exempt POSTs");
    }
    if (!listed.equals(exemption.reason())) {
      return Optional.of("is @IdempotencyExempt with a reason that differs from the list");
    }
    return Optional.empty();
  }

  /** Nome completo do método no formato do ArchUnit: classe, nome e tipos dos parâmetros. */
  static String fullName(Method method) {
    StringJoiner parameters = new StringJoiner(", ", "(", ")");
    for (Class<?> type : method.getParameterTypes()) {
      parameters.add(type.getName());
    }
    return method.getDeclaringClass().getName() + "." + method.getName() + parameters;
  }

  @Test
  void productionPostsUnderV1DeclareIdempotency() {
    postsUnderV1DeclareIdempotency(ROOT, EXEMPT_POSTS).allowEmptyShould(true).check(production);
  }

  /** Cada isento da lista existe na produção, com a anotação e o motivo da lista. */
  @Test
  void everyListedExemptionIsAnExemptPostInProduction() {
    for (Map.Entry<String, String> entry : EXEMPT_POSTS.entrySet()) {
      Optional<JavaMethod> method =
          production.stream()
              .flatMap(type -> type.getMethods().stream())
              .filter(candidate -> candidate.getFullName().equals(entry.getKey()))
              .findFirst();
      assertThat(method).as(entry.getKey()).isPresent();
      assertThat(method.orElseThrow().isAnnotatedWith(IdempotencyExempt.class))
          .as(entry.getKey())
          .isTrue();
      assertThat(method.orElseThrow().getAnnotationOfType(IdempotencyExempt.class).reason())
          .as(entry.getKey())
          .isEqualTo(entry.getValue());
    }
  }

  /** Isentos listados para as iscas: um com o motivo igual e um com motivo diferente. */
  static final Map<String, String> LISTED_BAIT_EXEMPTIONS =
      Map.of(
          FIXTURES + ".api.EnvelopeController.preview()",
          "Calcula a prévia do envelope e não grava nada.",
          FIXTURES + ".api.RootController.verify()",
          "Confere a assinatura do webhook, sem gravar.");

  private static final String NO_DECLARATION =
      " accepts POST under /v1 without @Idempotent or @IdempotencyExempt";

  /** Violações esperadas nas iscas, no formato do texto da regra. */
  static final List<String> BAIT_VIOLATIONS =
      List.of(
          bait("EnvelopeController.cancel()", NO_DECLARATION),
          bait("EnvelopeController.resend()", NO_DECLARATION),
          bait("EnvelopeController.remind()", NO_DECLARATION),
          bait("EnvelopeController.check()", " is @IdempotencyExempt without a reason"),
          bait(
              "EnvelopeController.estimate()",
              " is @IdempotencyExempt but missing from the list of exempt POSTs"),
          bait("EnvelopeController.copy()", " declares both @Idempotent and @IdempotencyExempt"),
          bait("RootController.test()", NO_DECLARATION),
          bait("RootController.create()", NO_DECLARATION),
          bait("RootController.stats()", NO_DECLARATION),
          bait(
              "RootController.verify()",
              " is @IdempotencyExempt with a reason that differs from the list"),
          bait("BareController.aliased()", NO_DECLARATION),
          bait("BareController.deep()", NO_DECLARATION),
          bait("ThingController.importThings()", NO_DECLARATION),
          bait("ExchangeController.run()", NO_DECLARATION),
          bait("ExchangeController.any()", NO_DECLARATION));

  /** Métodos das iscas que cumprem a regra ou ficam fora dela. */
  static final List<String> BAIT_COMPLIANT =
      List.of(
          "EnvelopeController.create()",
          "EnvelopeController.preview()",
          "EnvelopeController.list()",
          "EnvelopeController.replace()",
          "BareController.declared()",
          "BareController.outside()",
          "ThingController.create()",
          "ThingController.list()",
          "ExchangeController.create()",
          "ExchangeController.read()",
          "SigningPageController");

  private static String bait(String method, String text) {
    return FIXTURES + ".api." + method + text;
  }

  @Test
  void postWithoutTheIdempotencyDeclarationIsRejected() {
    JavaClasses fixtures = new ClassFileImporter().importPackages(FIXTURES);

    assertThatThrownBy(
            () -> postsUnderV1DeclareIdempotency(FIXTURES, LISTED_BAIT_EXEMPTIONS).check(fixtures))
        .isInstanceOf(AssertionError.class)
        .satisfies(error -> {
          String message = error.getMessage();
          assertThat(message)
              .contains("Rule 'classes that reside in a package '" + FIXTURES + "..'")
              .contains(
                  "should " + DESCRIPTION + "' was violated (" + BAIT_VIOLATIONS.size() + " times)")
              .contains(BAIT_VIOLATIONS);
          for (String compliant : BAIT_COMPLIANT) {
            assertThat(message).doesNotContain("." + compliant + " ");
          }
          assertThat(message).doesNotContain("SigningPageController");
        });
  }

  /** O endpoint de teste da idempotência, com {@code @Idempotent} em todo {@code POST}, passa. */
  @Test
  void idempotencyTestControllerFollowsTheRule() {
    JavaClasses tests =
        new ClassFileImporter().importPackages(ROOT + ".idempotency", ROOT + ".api.validation");
    assertThat(tests.contain(ROOT + ".idempotency.IdempotencyTestController")).isTrue();
    assertThat(tests.contain(ROOT + ".api.validation.BeanValidationTestController")).isTrue();

    postsUnderV1DeclareIdempotency(ROOT, Map.of()).check(tests);
  }
}
