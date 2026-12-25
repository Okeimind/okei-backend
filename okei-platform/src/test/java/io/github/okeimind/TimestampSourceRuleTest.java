package io.github.okeimind;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Nenhum código contorna a conferência do carimbo: o {@code OnlineTSPSource} do DSS só é criado, e
 * o {@code TSPSource} só é implementado, no adaptador {@code shared.adapters.tsa}. O resto do
 * código pede o carimbo à {@code TimestampPort} ou usa o {@code TSPSource} que ela expõe.
 *
 * <p>Limite: uma expressão lambda que implementa o {@code TSPSource} não aparece como classe para o
 * ArchUnit e fica fora da regra; a regra pega a classe que implementa, a subclasse do {@code
 * OnlineTSPSource} e a criação dele.
 */
class TimestampSourceRuleTest {

  static final String RULE_NAME = "OnlineTSPSource and TSPSource only in shared.adapters.tsa";

  private static final String ONLINE_TSP_SOURCE = "eu.europa.esig.dss.service.tsp.OnlineTSPSource";
  private static final String TSP_SOURCE = "eu.europa.esig.dss.spi.x509.tsp.TSPSource";

  static ArchRule onlyTheTsaAdapterCreatesOrImplementsTspSources(String root) {
    String adapter = root + ".shared.adapters.tsa";
    return classes()
        .should(
            new ArchCondition<JavaClass>(RULE_NAME) {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                if (isUnder(adapter, origin.getPackageName())) {
                  return;
                }
                if (!origin.isInterface() && origin.isAssignableTo(TSP_SOURCE)) {
                  events.add(
                      SimpleConditionEvent.violated(
                          origin, "Class <" + origin.getName() + "> implements " + TSP_SOURCE));
                }
                List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
                accesses.addAll(origin.getConstructorCallsFromSelf());
                accesses.addAll(origin.getConstructorReferencesFromSelf());
                for (JavaCodeUnitAccess<?> access : accesses) {
                  if (access.getTargetOwner().isAssignableTo(ONLINE_TSP_SOURCE)
                      && !access.getOriginOwner().isAssignableTo(ONLINE_TSP_SOURCE)) {
                    events.add(SimpleConditionEvent.violated(access, access.getDescription()));
                  }
                }
              }
            });
  }

  private static boolean isUnder(String root, String packageName) {
    return packageName.equals(root) || packageName.startsWith(root + ".");
  }

  @Test
  void productionCodeFollowsTheRule() {
    JavaClasses production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            // O okei-devtools entra só em escopo test e não é código de produção.
            .withImportOption(location -> !location.contains("/io/github/okeimind/devtools/"))
            .withImportOption(new SealSignerArtifact())
            .importPackages("io.github.okeimind");
    assertThat(production.contain("io.github.okeimind.shared.adapters.tsa.TsaTimestampAdapter"))
        .isTrue();
    onlyTheTsaAdapterCreatesOrImplementsTspSources("io.github.okeimind").check(production);
  }

  @Test
  void baitsOutsideTheAdapterAreRejected() {
    JavaClasses baits = new ClassFileImporter().importPackages("archfixtures.tsp");
    String base = "archfixtures.tsp.";
    assertThatThrownBy(
            () -> onlyTheTsaAdapterCreatesOrImplementsTspSources("archfixtures.tsp").check(baits))
        .isInstanceOf(AssertionError.class)
        .satisfies(error -> {
          String message = error.getMessage();
          assertThat(message)
              .contains(RULE_NAME)
              .contains(
                  base + "sealing.DirectTspCaller",
                  base + "sealing.OwnTspSource",
                  base + "audit.OnlineTspSubclass");
          assertThat(message)
              .doesNotContain(base + "sealing.PortTspUser")
              .doesNotContain(base + "shared.adapters.tsa.AdapterTspSource");
        });
  }
}
