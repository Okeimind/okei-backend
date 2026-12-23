package io.github.okeimind;

import com.tngtech.archunit.core.domain.JavaAnnotation;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethod;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Leitura dos mapeamentos do Spring MVC nas classes importadas pelo ArchUnit, para as regras de
 * build sobre métodos de controller: se o método é de rota, os caminhos e os métodos HTTP dele,
 * inclusive pelas anotações compostas ({@code PostMapping} e as outras).
 */
final class ControllerMappings {

  static final String CONTROLLER = "org.springframework.stereotype.Controller";
  static final String REQUEST_MAPPING = "org.springframework.web.bind.annotation.RequestMapping";

  private ControllerMappings() {}

  /** Classe anotada com {@code @Controller}, direto ou por anotação composta. */
  static boolean isController(JavaClass type) {
    return type.isAnnotatedWith(CONTROLLER) || type.isMetaAnnotatedWith(CONTROLLER);
  }

  /** Método com {@code RequestMapping}, direto ou por anotação composta. */
  static boolean isHandler(JavaMethod method) {
    return method.getAnnotations().stream().anyMatch(ControllerMappings::isMapping);
  }

  /** Caminhos dos mapeamentos entre as anotações; sem caminho declarado, "". */
  static List<String> paths(Iterable<? extends JavaAnnotation<?>> annotations) {
    List<String> paths = new ArrayList<>();
    for (JavaAnnotation<?> annotation : annotations) {
      if (!isMapping(annotation)) {
        continue;
      }
      for (String attribute : List.of("value", "path")) {
        annotation.get(attribute).ifPresent(value -> paths.addAll(texts(value)));
      }
    }
    return paths.isEmpty() ? List.of("") : paths;
  }

  /**
   * Métodos HTTP declarados nos mapeamentos, pelo atributo {@code method} do {@code RequestMapping}
   * ou pelo {@code RequestMapping} que anota a anotação composta. Vazio quando nenhum declara: o
   * Spring então aceita qualquer método.
   */
  static Set<String> httpMethods(Iterable<? extends JavaAnnotation<?>> annotations) {
    Set<String> methods = new LinkedHashSet<>();
    for (JavaAnnotation<?> annotation : annotations) {
      if (!isMapping(annotation)) {
        continue;
      }
      JavaAnnotation<?> mapping =
          annotation.getRawType().getName().equals(REQUEST_MAPPING)
              ? annotation
              : annotation.getRawType().getAnnotationOfType(REQUEST_MAPPING);
      mapping.get("method").ifPresent(value -> methods.addAll(texts(value)));
    }
    return methods;
  }

  /**
   * O método de rota aceita {@code POST}: declara {@code POST}, ou nem ele nem a classe declaram
   * método. Os métodos da classe e os do método se somam, como no Spring MVC.
   */
  static boolean acceptsPost(JavaClass controller, JavaMethod method) {
    Set<String> methods = new LinkedHashSet<>(httpMethods(controller.getAnnotations()));
    methods.addAll(httpMethods(method.getAnnotations()));
    return methods.isEmpty() || methods.contains("POST");
  }

  /** Algum caminho da classe somado a algum do método fica em {@code /v1} ou abaixo. */
  static boolean underV1(JavaClass controller, JavaMethod method) {
    for (String classPath : paths(controller.getAnnotations())) {
      for (String methodPath : paths(method.getAnnotations())) {
        String path = ("/" + classPath + "/" + methodPath).replaceAll("/+", "/");
        if (path.equals("/v1") || path.equals("/v1/") || path.startsWith("/v1/")) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean isMapping(JavaAnnotation<?> annotation) {
    JavaClass type = annotation.getRawType();
    return type.getName().equals(REQUEST_MAPPING) || type.isAnnotatedWith(REQUEST_MAPPING);
  }

  private static List<String> texts(Object value) {
    if (value instanceof Object[] values) {
      return Arrays.stream(values).map(ControllerMappings::name).toList();
    }
    return List.of(name(value));
  }

  /** Texto do valor; o valor de enum ({@code RequestMethod.POST}) sai pelo nome da constante. */
  private static String name(Object value) {
    if (value instanceof com.tngtech.archunit.core.domain.JavaEnumConstant constant) {
      return constant.name();
    }
    return String.valueOf(value);
  }
}
