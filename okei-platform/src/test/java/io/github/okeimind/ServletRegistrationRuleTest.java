package io.github.okeimind;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletContext;
import jakarta.servlet.annotation.WebServlet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.AbstractFilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.boot.web.servlet.ServletRegistrationBean;

/**
 * Regra de build: a aplicação não registra servlet próprio. Um servlet responde antes do {@code
 * DispatcherServlet}, e as regras das rotas partem dos controllers. São recusados o {@code
 * ServletRegistrationBean}, o {@code @WebServlet}, o {@code ServletContextInitializer}, a classe
 * que implementa {@code Servlet} e o método que devolve um desses tipos. O registro de filtro é um
 * {@code ServletContextInitializer} para o Spring Boot e passa.
 *
 * <p>O servlet também entra pelo Tomcat ou pelo {@code ServletContext}, até depois da conferência
 * da subida, e pode ser de uma biblioteca. Por isso são recusados o wrapper e o servidor do Tomcat,
 * todo método do contexto dele que não seja a leitura do host, os métodos do {@code ServletContext}
 * que registram ou criam servlet e a criação de qualquer {@code Servlet}. O registro por reflexão
 * não aparece no bytecode e escapa.
 */
class ServletRegistrationRuleTest {

  private static final String ROOT = "io.github.okeimind";
  private static final String FIXTURES = "archfixtures.servlet";

  private static final String DISPATCHER = "org.springframework.web.servlet.DispatcherServlet";
  private static final String HANDLER =
      "org.springframework.web.context.support.HttpRequestHandlerServlet";

  /** Classes que podem registrar servlet, com o motivo de cada uma em comentário. */
  private static final Set<String> ALLOWED = Set.of();

  /** Tipos do Tomcat por onde um servlet é registrado, com o que os estende. */
  private static final Set<Class<?>> TOMCAT_REGISTRATION =
      Set.of(Wrapper.class, Tomcat.class, TomcatWebServer.class);

  /** O que a aplicação pode chamar no contexto do Tomcat: chegar ao host, para as válvulas. */
  private static final Set<String> TOMCAT_CONTEXT_CALLS = Set.of("getParent");

  private static final Set<String> CONTEXT_REGISTRATION =
      Set.of("addServlet", "addJspFile", "createServlet");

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
    creations(type)
        .filter(call -> call.getTargetOwner().isAssignableTo(Servlet.class))
        .filter(call -> !type.isAssignableTo(Servlet.class))
        .map(call ->
            call.getOrigin().getFullName() + " creates a " + call.getTargetOwner().getName())
        .distinct()
        .forEach(problems::add);
    type.getCodeUnitAccessesFromSelf().stream()
        .filter(call -> call.getTargetOwner().isAssignableTo(ServletContext.class))
        .filter(call -> CONTEXT_REGISTRATION.contains(call.getName()))
        .map(call -> call.getOrigin().getFullName() + " calls ServletContext." + call.getName())
        .distinct()
        .forEach(problems::add);
    type.getCodeUnitAccessesFromSelf().stream()
        .filter(call -> call.getTargetOwner().isAssignableTo(Context.class))
        .filter(call -> !TOMCAT_CONTEXT_CALLS.contains(call.getName()))
        .map(
            call -> call.getOrigin().getFullName() + " calls " + call.getName() + " of the context")
        .distinct()
        .forEach(problems::add);
    type.getDirectDependenciesFromSelf().stream()
        .map(Dependency::getTargetClass)
        .filter(target -> TOMCAT_REGISTRATION.stream().anyMatch(target::isAssignableTo))
        .map(target -> type.getName() + " uses " + target.getName())
        .distinct()
        .forEach(problems::add);
    return problems;
  }

  /** As chamadas de construtor e as referências a ele ({@code Tipo::new}). */
  private static Stream<JavaCodeUnitAccess<?>> creations(JavaClass type) {
    return Stream.concat(
        type.getConstructorCallsFromSelf().stream(),
        type.getConstructorReferencesFromSelf().stream());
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
            base + "ServletBean.plain() returns a Servlet",
            base + "ServletBean.plain() creates a " + DISPATCHER,
            base + "SecondDispatcher.second() creates a " + DISPATCHER,
            base + "SecondDispatcher.second() calls ServletContext.addServlet",
            base + "LateServlet.late() creates a " + HANDLER,
            base + "RegisteredServlet.probe() creates a " + base + "RegisteredServlet$1",
            base + "LateServlet.late() calls addServletMappingDecoded of the context",
            base + "LateServlet uses org.apache.catalina.startup.Tomcat",
            base + "LateServlet uses org.springframework.boot.tomcat.TomcatWebServer",
            base + "WrapperChild uses org.apache.catalina.core.StandardWrapper",
            base + "ServletFactory.servlet() creates a " + HANDLER,
            base
                + "ContextRegistration.add(jakarta.servlet.ServletContext) calls"
                + " ServletContext.addServlet",
            base
                + "ContextRegistration.add(jakarta.servlet.ServletContext) calls"
                + " ServletContext.addJspFile",
            base
                + "ContextRegistration.add(jakarta.servlet.ServletContext) calls"
                + " ServletContext.createServlet");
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
