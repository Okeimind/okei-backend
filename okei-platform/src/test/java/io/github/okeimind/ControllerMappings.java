package io.github.okeimind;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethod;
import java.lang.reflect.AnnotatedElement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.service.annotation.HttpExchange;

/**
 * Leitura dos mapeamentos do Spring MVC nas classes importadas pelo ArchUnit, para as regras de
 * build sobre métodos de controller. O mapeamento é lido como o Spring MVC o lê: pela anotação
 * mesclada de {@code RequestMapping} ou de {@code HttpExchange}, em qualquer profundidade de
 * anotação composta, com os aliases resolvidos ({@code PostMapping}, {@code PostExchange}, uma
 * composta com o caminho num atributo de outro nome, um estereótipo de classe com o caminho
 * embutido).
 */
final class ControllerMappings {

  static final String CONTROLLER = "org.springframework.stereotype.Controller";

  private ControllerMappings() {}

  /** Classe anotada com {@code @Controller}, direto ou por anotação composta. */
  static boolean isController(JavaClass type) {
    return type.isAnnotatedWith(CONTROLLER) || type.isMetaAnnotatedWith(CONTROLLER);
  }

  /** Método com mapeamento de rota, direto ou por anotação composta. */
  static boolean isHandler(JavaMethod method) {
    return mapping(method.reflect()) != null;
  }

  /**
   * O método de rota aceita {@code POST}: declara {@code POST}, ou nem ele nem a classe declaram
   * método. Os métodos da classe e os do método se somam, como no Spring MVC.
   */
  static boolean acceptsPost(JavaClass controller, JavaMethod method) {
    Set<String> methods = methods(controller, method);
    return methods.isEmpty() || methods.contains("POST");
  }

  private static Set<String> methods(JavaClass controller, JavaMethod method) {
    Set<String> methods = new LinkedHashSet<>();
    Mapping type = mapping(controller.reflect());
    if (type != null) {
      methods.addAll(type.methods());
    }
    Mapping handler = mapping(method.reflect());
    if (handler != null) {
      methods.addAll(handler.methods());
    }
    return methods;
  }

  /** Algum caminho da classe somado a algum do método fica em {@code /v1} ou abaixo. */
  static boolean underV1(JavaClass controller, JavaMethod method) {
    return paths(controller, method).stream().anyMatch(ControllerMappings::isUnderV1);
  }

  /** Cada caminho da classe somado a cada um do método, com as barras normalizadas. */
  static List<String> paths(JavaClass controller, JavaMethod method) {
    Mapping type = mapping(controller.reflect());
    Mapping handler = mapping(method.reflect());
    List<String> classPaths = type == null ? List.of("") : type.paths();
    List<String> methodPaths = handler == null ? List.of("") : handler.paths();
    return classPaths.stream()
        .flatMap(classPath -> methodPaths.stream().map(path -> normalized(classPath + "/" + path)))
        .toList();
  }

  /** Cada método e caminho da rota, como {@code POST /v1/x}; {@code *} para todo método. */
  static List<String> routes(JavaClass controller, JavaMethod method) {
    Set<String> methods = methods(controller, method);
    return paths(controller, method).stream()
        .flatMap(
            path -> (methods.isEmpty() ? Set.of("*") : methods).stream().map(m -> m + " " + path))
        .toList();
  }

  /**
   * O primeiro segmento do caminho é texto fixo, sem variável, curinga nem expressão regular. Só
   * assim a comparação do {@link #isUnderV1} é exata: {@code /{segment}/x} e {@code /*&#47;x}
   * atendem {@code /v1/x} e não começam por {@code /v1}.
   */
  static boolean startsWithALiteral(String path) {
    return firstSegment(path).chars().noneMatch(character -> "{}*?".indexOf(character) >= 0);
  }

  /** O primeiro segmento vem de uma propriedade, que só a subida da aplicação resolve. */
  static boolean startsWithAPlaceholder(String path) {
    return firstSegment(path).contains("${");
  }

  private static String firstSegment(String path) {
    String normalized = normalized(path);
    int end = normalized.indexOf('/', 1);
    return end < 0 ? normalized.substring(1) : normalized.substring(1, end);
  }

  private static String normalized(String path) {
    return ("/" + path).replaceAll("/+", "/");
  }

  /** Caminho em {@code /v1} ou abaixo, com as barras normalizadas. */
  static boolean isUnderV1(String path) {
    String normalized = normalized(path);
    return normalized.equals("/v1") || normalized.equals("/v1/") || normalized.startsWith("/v1/");
  }

  /** Caminhos e métodos HTTP de um mapeamento; listas vazias quando não declarados. */
  record Mapping(List<String> paths, Set<String> methods) {}

  /**
   * Mapeamento mesclado do elemento: o {@code RequestMapping}, ou, sem ele, o {@code HttpExchange},
   * como o {@code RequestMappingHandlerMapping} faz. Nulo quando não há nenhum.
   */
  static @Nullable Mapping mapping(AnnotatedElement element) {
    RequestMapping request =
        AnnotatedElementUtils.findMergedAnnotation(element, RequestMapping.class);
    if (request != null) {
      Set<String> methods = new LinkedHashSet<>();
      for (RequestMethod method : request.method()) {
        methods.add(method.name());
      }
      return new Mapping(orEmpty(request.path()), methods);
    }
    HttpExchange exchange = AnnotatedElementUtils.findMergedAnnotation(element, HttpExchange.class);
    if (exchange != null) {
      Set<String> methods =
          exchange.method().isEmpty() ? Set.of() : Set.of(exchange.method().toUpperCase());
      return new Mapping(orEmpty(new String[] {exchange.url()}), methods);
    }
    return null;
  }

  private static List<String> orEmpty(String[] paths) {
    List<String> list = new ArrayList<>(Arrays.stream(paths).filter(p -> !p.isEmpty()).toList());
    return list.isEmpty() ? List.of("") : list;
  }
}
