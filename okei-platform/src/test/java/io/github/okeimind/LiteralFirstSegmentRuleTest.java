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
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Toda rota de controller começa por um segmento de texto fixo. As regras da {@code /v1} comparam o
 * texto do caminho com {@code /v1}, e uma rota como {@code /{segment}/x} atenderia {@code /v1/x}
 * sem passar por elas. O {@link IdempotentPostRoutesTest} cobra o mesmo das rotas registradas, já
 * com as propriedades resolvidas.
 */
class LiteralFirstSegmentRuleTest {

  private static final String ROOT = "io.github.okeimind";
  private static final String FIXTURES = "archfixtures.variablepath";

  /**
   * Caminhos cujo primeiro segmento vem de uma propriedade, por classe, com o motivo. A conferência
   * das rotas registradas prova que cada um resolve para texto fixo.
   */
  static final Map<String, String> PLACEHOLDER_PATHS =
      Map.of(
          // O Spring Boot lê o caminho de erro do contêiner desta mesma propriedade.
          "io.github.okeimind.api.error.ContainerErrorController", "/${server.error.path:/error}");

  static final String DESCRIPTION = "start every route with a literal segment";

  static ArchRule routesStartWithALiteral(String root) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .and(DescribedPredicate.describe("are controllers", ControllerMappings::isController))
        .should(
            new ArchCondition<JavaClass>(DESCRIPTION) {
              @Override
              public void check(JavaClass controller, ConditionEvents events) {
                for (JavaMethod method : controller.getAllMethods()) {
                  if (!ControllerMappings.isHandler(method)) {
                    continue;
                  }
                  for (String path : ControllerMappings.paths(controller, method)) {
                    if (!accepted(controller, path)) {
                      events.add(
                          SimpleConditionEvent.violated(
                              method, method.getFullName() + " maps " + path));
                    }
                  }
                }
              }
            });
  }

  private static boolean accepted(JavaClass controller, String path) {
    return ControllerMappings.startsWithAPlaceholder(path)
        ? path.equals(PLACEHOLDER_PATHS.get(controller.getName()))
        : ControllerMappings.startsWithALiteral(path);
  }

  @Test
  void productionRoutesStartWithALiteralSegment() {
    JavaClasses production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .withImportOption(location -> !location.contains("/io/github/okeimind/devtools/"))
            .importPackages(ROOT);

    assertThat(PLACEHOLDER_PATHS.keySet())
        .allSatisfy(name -> assertThat(production.contain(name)).isTrue());
    routesStartWithALiteral(ROOT).check(production);
  }

  @Test
  void variableWildcardAndUnlistedPropertyAreRejected() {
    JavaClasses fixtures = new ClassFileImporter().importPackages(FIXTURES);
    String variable = FIXTURES + ".api.VariablePathController.";

    assertThatThrownBy(() -> routesStartWithALiteral(FIXTURES).check(fixtures))
        .isInstanceOf(AssertionError.class)
        .satisfies(error ->
            assertThat(error.getMessage())
                .contains("should " + DESCRIPTION + "' was violated (5 times)")
                .contains(
                    variable + "pattern() maps /{version:v1}/x",
                    variable + "variable() maps /{segment}/x",
                    variable + "character() maps /v?/x",
                    variable + "wildcard() maps /*/x",
                    FIXTURES + ".api.PlaceholderPathController.property() maps /${qualquer}/x")
                .doesNotContain("LiteralPathController"));
  }

  @Test
  void firstSegmentIsReadFromTheWholePath() {
    for (String path : List.of("/v1/x", "/s/{token}", "v1/{id}/*", "/", "")) {
      assertThat(ControllerMappings.startsWithALiteral(path)).as(path).isTrue();
    }
    for (String path : List.of("/{*path}", "/**", "{id}", "//*/x", "/a{b}/x", "/#{bean.path}/x")) {
      assertThat(ControllerMappings.startsWithALiteral(path)).as(path).isFalse();
    }
  }
}
