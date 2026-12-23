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
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Regra de build: todo método de controller que aceita {@code POST} sob {@code /v1/**} declara
 * {@link Idempotent}, que diz que a rota aceita o {@code Idempotency-Key}. A chave continua
 * opcional em cada requisição; a regra prende a declaração da rota. O {@code POST} sem efeito
 * colateral passa só com {@link IdempotencyExempt}, com o motivo em texto, e com uma entrada em
 * {@link #EXEMPT_POSTS} com o mesmo motivo.
 *
 * <p>Aceita {@code POST} o método com {@code PostMapping}, com {@code RequestMapping} que declara
 * {@code POST} (no método ou na classe) e com {@code RequestMapping} sem método nenhum, que o
 * Spring MVC liga a todos.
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
                  violation(method, exempt)
                      .ifPresent(text ->
                          events.add(
                              SimpleConditionEvent.violated(
                                  method, method.getFullName() + " " + text)));
                }
              }
            });
  }

  private static Optional<String> violation(JavaMethod method, Map<String, String> exempt) {
    boolean idempotent = method.isAnnotatedWith(Idempotent.class);
    Optional<String> reason =
        method.isAnnotatedWith(IdempotencyExempt.class)
            ? Optional.of(method.getAnnotationOfType(IdempotencyExempt.class).reason())
            : Optional.empty();
    if (idempotent && reason.isPresent()) {
      return Optional.of("declares both @Idempotent and @IdempotencyExempt");
    }
    if (idempotent) {
      return Optional.empty();
    }
    if (reason.isEmpty()) {
      return Optional.of("accepts POST under /v1 without @Idempotent or @IdempotencyExempt");
    }
    if (reason.get().isBlank()) {
      return Optional.of("is @IdempotencyExempt without a reason");
    }
    String listed = exempt.get(method.getFullName());
    if (listed == null) {
      return Optional.of("is @IdempotencyExempt but missing from the list of exempt POSTs");
    }
    if (!listed.equals(reason.get())) {
      return Optional.of("is @IdempotencyExempt with a reason that differs from the list");
    }
    return Optional.empty();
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

  @Test
  void postWithoutTheIdempotencyDeclarationIsRejected() {
    String envelopes = FIXTURES + ".api.EnvelopeController.";
    String webhooks = FIXTURES + ".api.RootController.";
    JavaClasses fixtures = new ClassFileImporter().importPackages(FIXTURES);
    Map<String, String> listed =
        Map.of(
            envelopes + "preview()", "Calcula a prévia do envelope e não grava nada.",
            webhooks + "verify()", "Confere a assinatura do webhook, sem gravar.");

    assertThatThrownBy(() -> postsUnderV1DeclareIdempotency(FIXTURES, listed).check(fixtures))
        .isInstanceOf(AssertionError.class)
        .satisfies(error -> {
          String message = error.getMessage();
          assertThat(message)
              .contains("Rule 'classes that reside in a package '" + FIXTURES + "..'")
              .contains("should " + DESCRIPTION + "' was violated (9 times)")
              .contains(
                  envelopes + "cancel() accepts POST under /v1 without",
                  envelopes + "resend() accepts POST under /v1 without",
                  envelopes + "remind() accepts POST under /v1 without",
                  envelopes + "check() is @IdempotencyExempt without a reason",
                  envelopes + "estimate() is @IdempotencyExempt but missing from the list",
                  envelopes + "copy() declares both",
                  webhooks + "test() accepts POST under /v1 without",
                  webhooks + "create() accepts POST under /v1 without",
                  webhooks + "verify() is @IdempotencyExempt with a reason that differs")
              .doesNotContain(envelopes + "create()")
              .doesNotContain(envelopes + "preview()")
              .doesNotContain(envelopes + "list()")
              .doesNotContain(envelopes + "replace()")
              .doesNotContain("SigningPageController");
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
