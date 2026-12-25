package io.github.okeimind.api.limits;

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletRegistration;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.web.servlet.DispatcherServlet;

/**
 * Confere, na subida do papel {@code api}, que só o {@code DispatcherServlet} da aplicação atende a
 * {@code /v1}. O {@link ControllerRoutesOnly} olha os mapeamentos dentro dele, e um servlet próprio
 * responderia antes, sem passar pelas regras do corpo, da idempotência e do escopo.
 */
public final class DispatcherServletOnly implements SmartInitializingSingleton {

  /** Nome com que o Spring Boot registra o servlet da aplicação. */
  private static final String APPLICATION_SERVLET = "dispatcherServlet";

  private final ObjectProvider<ServletContext> context;

  DispatcherServletOnly(ObjectProvider<ServletContext> context) {
    this.context = context;
  }

  /** Roda depois que o contêiner registrou os servlets e antes de a porta abrir. */
  @Override
  public void afterSingletonsInstantiated() {
    context.ifAvailable(servlets -> {
      List<String> refused = refused(servlets.getServletRegistrations());
      if (!refused.isEmpty()) {
        throw new IllegalStateException(
            "Refusing to start: only the DispatcherServlet of the application serves the /v1, and"
                + " these servlets may reach it: "
                + String.join(", ", refused));
      }
    });
  }

  /** Nomes dos servlets, além do da aplicação, que podem atender um caminho da {@code /v1}. */
  static List<String> refused(Map<String, ? extends ServletRegistration> registrations) {
    return registrations.values().stream()
        .filter(servlet -> !isOfTheApplication(servlet))
        .filter(servlet ->
            servlet.getMappings().stream().anyMatch(DispatcherServletOnly::reachesTheApi))
        .map(ServletRegistration::getName)
        .sorted()
        .toList();
  }

  private static boolean isOfTheApplication(ServletRegistration servlet) {
    return APPLICATION_SERVLET.equals(servlet.getName())
        && DispatcherServlet.class.getName().equals(servlet.getClassName());
  }

  /** O mapeamento por extensão ({@code *.json}) e o padrão ({@code /}) também alcançam a API. */
  private static boolean reachesTheApi(String mapping) {
    return mapping.equals("/v1")
        || mapping.startsWith("/v1/")
        || mapping.equals("/*")
        || mapping.equals("/")
        || mapping.startsWith("*.");
  }
}
