package io.github.okeimind.api.limits;

import io.github.okeimind.api.BinaryBody;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping;

/**
 * Confere, na subida do papel {@code api}, a lista de operações binárias contra as rotas que o
 * Spring MVC registrou, nos dois sentidos: rota com parâmetro {@link BinaryBody} fora da lista e
 * item da lista que não corresponde a exatamente uma rota com esse parâmetro. Com qualquer dos
 * dois, a aplicação não sobe: a rota sairia do teto de 256 KiB sem passar pela regra do corpo, ou o
 * contrário.
 */
public final class BinaryUploadRoutes implements SmartInitializingSingleton {

  private final BinaryUploads uploads;
  private final ObjectProvider<RequestMappingInfoHandlerMapping> mappings;

  BinaryUploadRoutes(
      BinaryUploads uploads, ObjectProvider<RequestMappingInfoHandlerMapping> mappings) {
    this.uploads = uploads;
    this.mappings = mappings;
  }

  @Override
  public void afterSingletonsInstantiated() {
    List<String> conflicts = conflicts(uploads, mappings.stream().toList());
    if (!conflicts.isEmpty()) {
      throw new IllegalStateException(
          "Refusing to start: the binary uploads do not match the registered routes: "
              + String.join("; ", conflicts));
    }
  }

  /** Diferenças entre a lista e as rotas registradas; vazia quando as duas batem. */
  public static List<String> conflicts(
      BinaryUploads uploads, Collection<? extends RequestMappingInfoHandlerMapping> mappings) {
    List<String> registered = binaryRoutes(mappings);
    List<String> conflicts = new ArrayList<>();
    for (String route : registered) {
      if (!uploads.contains(route)) {
        conflicts.add("route with a BinaryBody outside the list: " + route);
      }
    }
    for (BinaryUpload upload : uploads.operations()) {
      long matches = registered.stream().filter(upload.route()::equals).count();
      if (matches != 1) {
        conflicts.add(
            "listed upload matches "
                + matches
                + " registered routes with a BinaryBody: "
                + upload.route());
      }
    }
    return conflicts;
  }

  /**
   * Rotas registradas com parâmetro {@link BinaryBody}, uma por método e caminho. Rota que aceita
   * todo método sai com {@code *}, que nenhum item da lista tem.
   */
  public static List<String> binaryRoutes(
      Collection<? extends RequestMappingInfoHandlerMapping> mappings) {
    List<String> routes = new ArrayList<>();
    for (RequestMappingInfoHandlerMapping mapping : mappings) {
      for (Map.Entry<RequestMappingInfo, HandlerMethod> entry :
          mapping.getHandlerMethods().entrySet()) {
        if (Arrays.stream(entry.getValue().getMethod().getParameterTypes())
            .anyMatch(BinaryBody.class::isAssignableFrom)) {
          routes.addAll(routesOf(entry.getKey()));
        }
      }
    }
    return routes;
  }

  /** Cada método e caminho da rota, no formato de {@link BinaryUpload#route()}. */
  public static List<String> routesOf(RequestMappingInfo info) {
    Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
    List<String> names =
        methods.isEmpty() ? List.of("*") : methods.stream().map(RequestMethod::name).toList();
    return info.getPatternValues().stream()
        .flatMap(path -> names.stream().map(name -> name + " " + path))
        .toList();
  }
}
