package io.github.okeimind;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import jakarta.servlet.Servlet;
import jakarta.servlet.annotation.WebServlet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.AbstractFilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.boot.web.servlet.ServletRegistrationBean;

/**
 * Regra de build: a aplicação não registra servlet próprio. Um servlet responde antes do {@code
 * DispatcherServlet}, e as regras das rotas partem dos controllers. São recusados o {@code
 * ServletRegistrationBean}, o {@code @WebServlet}, o {@code ServletContextInitializer}, a classe
 * que implementa {@code Servlet} e o método que devolve um desses tipos. O registro de filtro é um
 * {@code ServletContextInitializer} para o Spring Boot e passa.
 */
class ServletRegistrationRuleTest {

  private static final String ROOT = "io.github.okeimind";
  private static final String FIXTURES = "archfixtures.servlet";

  /** Classes que podem registrar servlet, com o motivo de cada uma em comentário. */
  private static final Set<String> ALLOWED = Set.of();

  static ArchRule applicationRegistersNoServlet(String root, Set<String> allowed) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>("not register nor implement a servlet") {
              @Override
              public void check(JavaClass type, ConditionEvents events) {
                if (!allowed.contains(type.getName())) {
                  problems(type)
                      .forEach(text -> events.add(SimpleConditionEvent.violated(type, text)));
                }
              }
            });
  }

  private static List<String> problems(JavaClass type) {
    List<String> problems = new ArrayList<>();
    if (type.isAnnotatedWith(WebServlet.class) || type.isMetaAnnotatedWith(WebServlet.class)) {
      problems.add(type.getName() + " has @WebServlet");
    }
    if (registersServlets(type)) {
      problems.add(type.getName() + " is a " + kind(type));
    }
    type.getMethods().stream()
        .filter(method -> registersServlets(method.getRawReturnType()))
        .map(method -> method.getFullName() + " returns a " + kind(method.getRawReturnType()))
        .forEach(problems::add);
    type.getConstructorCallsFromSelf().stream()
        .filter(call -> call.getTargetOwner().isAssignableTo(ServletRegistrationBean.class))
        .map(call -> call.getOrigin().getFullName() + " creates a ServletRegistrationBean")
        .distinct()
        .forEach(problems::add);
    return problems;
  }

  private static boolean registersServlets(JavaClass type) {
    return type.isAssignableTo(Servlet.class)
        || (type.isAssignableTo(ServletContextInitializer.class)
            && !type.isAssignableTo(AbstractFilterRegistrationBean.class));
  }

  private static String kind(JavaClass type) {
    if (type.isAssignableTo(ServletRegistrationBean.class)) {
      return "ServletRegistrationBean";
    }
    return type.isAssignableTo(Servlet.class) ? "Servlet" : "ServletContextInitializer";
  }

  @Test
  void productionRegistersNoServlet() {
    JavaClasses production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(ROOT);

    applicationRegistersNoServlet(ROOT, ALLOWED).check(production);
  }

  @Test
  void eachFormIsRejectedAndTheFilterPasses() {
    String base = FIXTURES + ".";
    assertThat(details(Set.of()))
        .containsExactlyInAnyOrder(
            base + "RegisteredServlet.probe() returns a ServletRegistrationBean",
            base + "RegisteredServlet.probe() creates a ServletRegistrationBean",
            base + "RegisteredServlet$1 is a Servlet",
            base + "SecondDispatcher.second() returns a ServletContextInitializer",
            base + "AnnotatedServlet has @WebServlet",
            base + "AnnotatedServlet is a Servlet",
            base + "OwnServlet is a Servlet",
            base + "OwnInitializer is a ServletContextInitializer",
            base + "ServletBean.plain() returns a Servlet");
  }

  @Test
  void onlyTheListedClassPasses() {
    assertThat(details(Set.of(FIXTURES + ".OwnServlet")))
        .noneMatch(text -> text.contains("OwnServlet"))
        .anyMatch(text -> text.contains("AnnotatedServlet"));
  }

  private static List<String> details(Set<String> allowed) {
    return applicationRegistersNoServlet(FIXTURES, allowed)
        .evaluate(new ClassFileImporter().importPackages(FIXTURES))
        .getFailureReport()
        .getDetails();
  }
}
