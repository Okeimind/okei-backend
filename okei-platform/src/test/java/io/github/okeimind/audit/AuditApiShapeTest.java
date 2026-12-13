package io.github.okeimind.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.lang.reflect.Executable;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * A interface pública do módulo {@code audit} não recebe ator nem {@code on_behalf_of}: nenhum
 * método ou construtor público das classes da raiz do pacote aceita um {@link AuditActor}, um
 * {@link ActorType} ou parâmetro com nome de ator ou de {@code on_behalf_of}. O ator vem só do
 * {@link ActorContext}, que é o ponto de declaração e fica de fora, como o próprio {@link
 * AuditActor}.
 */
class AuditApiShapeTest {

  private static final String ROOT = "io.github.okeimind.audit";

  /** Tipos que declaram ou descrevem o ator, fora da varredura. */
  private static final Set<String> DECLARATION_TYPES =
      Set.of(ActorContext.class.getName(), AuditActor.class.getName());

  /** Classes públicas da raiz do pacote, sem as internas e sem os testes. */
  private static List<Class<?>> publicTypes(String root) {
    return new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(root)
            .stream()
            .filter(type -> type.getPackageName().equals(root))
            .map(JavaClass::reflect)
            .filter(type -> Modifier.isPublic(type.getModifiers()))
            .toList();
  }

  private static List<Class<?>> fixtureTypes() {
    return new ClassFileImporter()
        .importPackages("archfixtures.auditshape.audit").stream().map(JavaClass::reflect).toList();
  }

  /** Parâmetros que trazem ator ou {@code on_behalf_of}, como {@code Classe.método(parâmetro)}. */
  static List<String> actorParameters(List<Class<?>> types) {
    List<String> found = new ArrayList<>();
    for (Class<?> type : types) {
      if (DECLARATION_TYPES.contains(type.getName())) {
        continue;
      }
      Stream.<Executable>concat(
              Stream.of(type.getDeclaredMethods()), Stream.of(type.getDeclaredConstructors()))
          .filter(executable -> Modifier.isPublic(executable.getModifiers()))
          .forEach(executable -> {
            for (Parameter parameter : executable.getParameters()) {
              assertThat(parameter.isNamePresent()).as("compiled with -parameters").isTrue();
              String name = parameter.getName().toLowerCase(Locale.ROOT);
              Class<?> parameterType = parameter.getType();
              if (parameterType == AuditActor.class
                  || parameterType == ActorType.class
                  || name.contains("actor")
                  || name.contains("behalf")) {
                found.add(
                    type.getSimpleName()
                        + "."
                        + executable.getName().replaceAll(".*\\.", "")
                        + "("
                        + parameter.getName()
                        + ")");
              }
            }
          });
    }
    found.sort(null);
    return found;
  }

  @Test
  void noPublicMethodOfTheModuleTakesTheActorOrOnBehalfOf() {
    List<Class<?>> types = publicTypes(ROOT);
    assertThat(types).contains(AuditTrail.class, AuditScope.class, AppendedEvent.class);

    assertThat(actorParameters(types)).isEmpty();
  }

  @Test
  void scanPointsToEachBaitAndAcceptsTheCompliantTrail() {
    assertThat(actorParameters(fixtureTypes()))
        .containsExactly(
            "BaitTrail.append(actor)",
            "BaitTrail.appendAs(actorId)",
            "BaitTrail.appendAs(actorType)",
            "BaitTrail.appendOnBehalf(onBehalfOf)");
  }

  @Test
  void auditTrailTakesOnlyTheScopeTheTypeAndTheData() {
    assertThat(
            Stream.of(AuditTrail.class.getDeclaredMethods())
                .map(method -> method.getName() + List.of(method.getParameterTypes()))
                .sorted())
        .containsExactly(
            "append[class io.github.okeimind.audit.AuditScope, class java.lang.String,"
                + " interface java.util.Map]",
            "startChain[class io.github.okeimind.audit.AuditScope]");
  }

  @Test
  void actorDeclarationIsTheOnlyPlaceThatTakesTheActor() {
    assertThat(
            Stream.of(ActorContext.class.getDeclaredMethods())
                .filter(method -> Modifier.isPublic(method.getModifiers()))
                .filter(method -> List.of(method.getParameterTypes()).contains(AuditActor.class))
                .map(java.lang.reflect.Method::getName)
                .sorted())
        .containsExactly("call", "run");
  }
}
