package io.github.okeimind;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonIgnoreType;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * Regra de build: nenhum tipo lido do corpo de uma operação da {@code /v1} usa as anotações do
 * Jackson que fazem o nome do campo sair errado no 422 ou que a leitura estrita não aceita. O corpo
 * polimórfico devolve {@code [].campo} no lugar do nome, o tipo ou o campo ignorado devolve o nome
 * Java, e o {@code @JsonUnwrapped} faz a leitura recusar como desconhecido um campo do contrato.
 *
 * <p>Os tipos conferidos são o do {@code @RequestBody}, os dos campos dele, os dos construtores e
 * os dos métodos de um argumento, com os argumentos genéricos, os elementos de lista, as
 * superclasses e as interfaces, em qualquer profundidade.
 */
class StrictBodyAnnotationsRuleTest {

  private static final String ROOT = "io.github.okeimind";
  private static final String FIXTURES = "archfixtures.strictbody";

  /** Recusadas na classe, no campo, no construtor e no método. */
  private static final List<Class<? extends Annotation>> ANYWHERE =
      List.of(JsonTypeInfo.class, JsonSubTypes.class, JsonUnwrapped.class, JsonIgnoreType.class);

  /** Recusada só na classe. */
  private static final Class<? extends Annotation> ON_THE_CLASS = JsonIgnoreProperties.class;

  private static final String REASON =
      ": the 422 would name the field wrong, or the strict reader would refuse the body";

  static ArchRule bodiesKeepTheNameOfTheirFields(String root) {
    return classes()
        .that()
        .resideInAPackage(root + "..")
        .should(
            new ArchCondition<JavaClass>(
                "read no /v1 body with the Jackson annotations that hide the name of a field") {
              @Override
              public void check(JavaClass controller, ConditionEvents events) {
                if (!ControllerMappings.isController(controller)) {
                  return;
                }
                for (JavaMethod method : controller.getAllMethods()) {
                  if (ControllerMappings.isHandler(method)
                      && ControllerMappings.underV1(controller, method)) {
                    problems(method.reflect())
                        .forEach(text ->
                            events.add(
                                SimpleConditionEvent.violated(
                                    method, method.getName() + " reads " + text + REASON)));
                  }
                }
              }
            });
  }

  /** As anotações recusadas nos tipos lidos do corpo da operação. */
  private static List<String> problems(Method handler) {
    List<String> problems = new ArrayList<>();
    for (Parameter parameter : handler.getParameters()) {
      if (AnnotatedElementUtils.isAnnotated(parameter, RequestBody.class)) {
        for (Class<?> type : reachable(parameter.getParameterizedType())) {
          problems.addAll(refused(type));
        }
      }
    }
    return problems;
  }

  private static Collection<String> refused(Class<?> type) {
    Set<String> refused = new LinkedHashSet<>();
    List<Class<? extends Annotation>> onTheClass = new ArrayList<>(ANYWHERE);
    onTheClass.add(ON_THE_CLASS);
    for (Class<? extends Annotation> annotation : onTheClass) {
      if (AnnotatedElementUtils.isAnnotated(type, annotation)) {
        refused.add(type.getSimpleName() + " with @" + annotation.getSimpleName());
      }
    }
    for (AnnotatedElement member : members(type)) {
      for (Class<? extends Annotation> annotation : ANYWHERE) {
        if (AnnotatedElementUtils.isAnnotated(member, annotation)) {
          refused.add(
              "a member of " + type.getSimpleName() + " with @" + annotation.getSimpleName());
        }
      }
    }
    return refused;
  }

  /** Campos, métodos e parâmetros: o Jackson aceita a anotação em qualquer um deles. */
  private static List<AnnotatedElement> members(Class<?> type) {
    List<AnnotatedElement> members = new ArrayList<>(List.of(type.getDeclaredFields()));
    for (Constructor<?> constructor : type.getDeclaredConstructors()) {
      members.addAll(List.of(constructor.getParameters()));
    }
    for (Method method : type.getDeclaredMethods()) {
      members.add(method);
      members.addAll(List.of(method.getParameters()));
    }
    return members;
  }

  /** Os tipos da aplicação que a leitura do corpo alcança, cada um uma vez. */
  private static Set<Class<?>> reachable(Type body) {
    Set<Class<?>> found = new LinkedHashSet<>();
    Deque<Type> pending = new ArrayDeque<>(List.of(body));
    while (!pending.isEmpty()) {
      switch (pending.pop()) {
        case ParameterizedType generic -> {
          pending.push(generic.getRawType());
          pending.addAll(List.of(generic.getActualTypeArguments()));
        }
        case GenericArrayType array -> pending.push(array.getGenericComponentType());
        case WildcardType wildcard -> pending.addAll(List.of(wildcard.getUpperBounds()));
        case Class<?> array when array.isArray() -> pending.push(array.getComponentType());
        case Class<?> type when isOfTheApplication(type) && found.add(type) ->
            pending.addAll(readTypes(type));
        default -> {
          // tipo de biblioteca, já visto ou variável de tipo, cujo valor vem de quem a declara
        }
      }
    }
    return found;
  }

  private static List<Type> readTypes(Class<?> type) {
    List<Type> types = new ArrayList<>(List.of(type.getGenericInterfaces()));
    if (type.getGenericSuperclass() != null) {
      types.add(type.getGenericSuperclass());
    }
    Arrays.stream(type.getDeclaredFields()).map(Field::getGenericType).forEach(types::add);
    for (Constructor<?> constructor : type.getDeclaredConstructors()) {
      types.addAll(List.of(constructor.getGenericParameterTypes()));
    }
    for (Method method : type.getDeclaredMethods()) {
      if (method.getParameterCount() == 1) {
        types.addAll(List.of(method.getGenericParameterTypes()));
      }
    }
    return types;
  }

  private static boolean isOfTheApplication(Class<?> type) {
    return type.getName().startsWith(ROOT + ".") || type.getName().startsWith("archfixtures.");
  }

  @Test
  void productionBodiesKeepTheNameOfTheirFields() {
    JavaClasses production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(ROOT);

    bodiesKeepTheNameOfTheirFields(ROOT).check(production);
  }

  /** Os DTOs dos controllers de teste, que passam pela leitura estrita real, seguem a regra. */
  @Test
  void testBodiesReadByTheStrictReaderPass() {
    JavaClasses tests =
        new ClassFileImporter()
            .importPackages(ROOT + ".api.validation", ROOT + ".idempotency", ROOT + ".shared");
    assertThat(tests.contain(ROOT + ".api.validation.BeanValidationTestController")).isTrue();

    bodiesKeepTheNameOfTheirFields(ROOT).check(tests);
  }

  @Test
  void eachAnnotationIsRejectedAndTheCleanBodyPasses() {
    assertThat(
            bodiesKeepTheNameOfTheirFields(FIXTURES)
                .evaluate(new ClassFileImporter().importPackages(FIXTURES))
                .getFailureReport()
                .getDetails())
        .containsExactlyInAnyOrder(
            "drawing reads Shape with @JsonTypeInfo" + REASON,
            "gallery reads Figure with @JsonSubTypes" + REASON,
            "person reads a member of Person with @JsonUnwrapped" + REASON,
            "batch reads Origin with @JsonIgnoreType" + REASON,
            "report reads Report with @JsonIgnoreProperties" + REASON,
            "order reads Base with @JsonIgnoreProperties" + REASON,
            "order reads Item with @JsonIgnoreType" + REASON,
            "order reads Extra with @JsonIgnoreType" + REASON);
  }
}
