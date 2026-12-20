package io.github.okeimind.api.error;

import io.github.okeimind.shared.UuidV7Generator;
import org.apache.catalina.Host;
import org.apache.catalina.Lifecycle;
import org.apache.catalina.Valve;
import org.apache.catalina.core.StandardHost;
import org.apache.catalina.valves.ErrorReportValve;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import tools.jackson.databind.json.JsonMapper;

/**
 * Troca a válvula de erro do host do Tomcat pela {@link JsonErrorReportValve}. A troca roda quando
 * o host começa a subir, depois de todo customizador, e tira qualquer outro {@link
 * ErrorReportValve} do host, inclusive o que o Spring Boot acrescenta.
 */
@Configuration(proxyBeanMethods = false)
public class ContainerErrorConfiguration {

  @Bean
  @Order(Ordered.LOWEST_PRECEDENCE)
  WebServerFactoryCustomizer<TomcatServletWebServerFactory> jsonErrorReportValve(
      UuidV7Generator ids) {
    JsonMapper json = JsonMapper.builder().build();
    return factory ->
        factory.addContextCustomizers(context -> {
          Host host = (Host) context.getParent();
          if (host instanceof StandardHost standard) {
            standard.setErrorReportValveClass(JsonErrorReportValve.class.getName());
          }
          host.addLifecycleListener(event -> {
            if (Lifecycle.BEFORE_START_EVENT.equals(event.getType())) {
              install(host, new JsonErrorReportValve(ids, json));
            }
          });
        });
  }

  private static void install(Host host, JsonErrorReportValve valve) {
    for (Valve existing : host.getPipeline().getValves()) {
      if (existing instanceof ErrorReportValve) {
        host.getPipeline().removeValve(existing);
      }
    }
    host.getPipeline().addValve(valve);
  }
}
