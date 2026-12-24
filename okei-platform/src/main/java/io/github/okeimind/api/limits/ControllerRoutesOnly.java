package io.github.okeimind.api.limits;

import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.function.support.RouterFunctionMapping;
import org.springframework.web.servlet.handler.AbstractHandlerMapping;
import org.springframework.web.servlet.handler.AbstractUrlHandlerMapping;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Confere, na subida do papel {@code api}, que só método de controller atende a {@code /v1}. As
 * regras do corpo, da idempotência e do primeiro segmento partem das rotas de controller, e uma
 * rota de outro mapeamento escaparia de todas. Rota funcional é recusada em qualquer caminho. Um
 * mapeamento de tipo desconhecido também é recusado, porque não há como listar o que ele atende.
 */
public final class ControllerRoutesOnly implements SmartInitializingSingleton {

  private final ListableBeanFactory beans;

  ControllerRoutesOnly(ListableBeanFactory beans) {
    this.beans = beans;
  }

  @Override
  public void afterSingletonsInstantiated() {
    List<String> refused = refused(mappings(beans));
    if (!refused.isEmpty()) {
      throw new IllegalStateException(
          "Refusing to start: only controllers serve the /v1, and these handler mappings may reach"
              + " it: "
              + String.join(", ", refused));
    }
  }

  /** Os mapeamentos que o {@code DispatcherServlet} usa, pelo nome do bean. */
  public static Map<String, HandlerMapping> mappings(ListableBeanFactory beans) {
    return BeanFactoryUtils.beansOfTypeIncludingAncestors(beans, HandlerMapping.class, true, false);
  }

  /**
   * Nomes dos mapeamentos, além do dos controllers, que podem atender um caminho da {@code /v1}.
   */
  public static List<String> refused(Map<String, HandlerMapping> mappings) {
    return mappings.entrySet().stream()
        .filter(entry -> !(entry.getValue() instanceof RequestMappingHandlerMapping))
        .filter(entry -> mayServeTheApi(entry.getValue()))
        .map(Map.Entry::getKey)
        .sorted()
        .toList();
  }

  private static boolean mayServeTheApi(HandlerMapping mapping) {
    if (mapping instanceof AbstractHandlerMapping handlers
        && handlers.getDefaultHandler() != null) {
      return true;
    }
    return switch (mapping) {
      case RouterFunctionMapping functional -> functional.getRouterFunction() != null;
      case AbstractUrlHandlerMapping urls ->
          urls.getHandlerMap().keySet().stream().anyMatch(ControllerRoutesOnly::reachesTheApi);
      case RequestMappingInfoHandlerMapping methods ->
          methods.getHandlerMethods().keySet().stream()
              .map(RequestMappingInfo::getPatternValues)
              .flatMap(patterns -> patterns.stream())
              .anyMatch(ControllerRoutesOnly::reachesTheApi);
      default -> true;
    };
  }

  /** O primeiro segmento é {@code v1}, ou tem variável ou curinga e pode ser {@code v1}. */
  private static boolean reachesTheApi(String pattern) {
    String path = pattern.replaceAll("^/+", "");
    int end = path.indexOf('/');
    String first = end < 0 ? path : path.substring(0, end);
    return first.equals("v1") || first.chars().anyMatch(symbol -> "{}*?".indexOf(symbol) >= 0);
  }
}
