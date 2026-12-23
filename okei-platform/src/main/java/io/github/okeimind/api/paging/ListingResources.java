package io.github.okeimind.api.paging;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.core.MethodParameter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * O recurso de cada {@link Listing} é único entre os controllers do contexto. O recurso entra na
 * ligação do cursor, e duas listagens com o mesmo recurso aceitariam o cursor uma da outra.
 */
final class ListingResources {

  private ListingResources() {}

  /**
   * Recusa a subida quando dois métodos declaram o mesmo recurso.
   *
   * @throws IllegalStateException com o recurso e os dois métodos
   */
  static void requireUnique(Collection<RequestMappingHandlerMapping> mappings) {
    Map<String, String> owners = new TreeMap<>();
    Set<Method> seen = new HashSet<>();
    for (RequestMappingHandlerMapping mapping : mappings) {
      for (HandlerMethod handler : mapping.getHandlerMethods().values()) {
        if (!seen.add(handler.getMethod())) {
          continue;
        }
        for (MethodParameter parameter : handler.getMethodParameters()) {
          Listing listing = parameter.getParameterAnnotation(Listing.class);
          if (listing == null) {
            continue;
          }
          String method = handler.getBeanType().getName() + "." + handler.getMethod().getName();
          String previous = owners.putIfAbsent(listing.resource(), method);
          if (previous != null) {
            throw new IllegalStateException(
                "Refusing to start: listings "
                    + previous
                    + " and "
                    + method
                    + " declare the same resource "
                    + listing.resource());
          }
        }
      }
    }
  }
}
