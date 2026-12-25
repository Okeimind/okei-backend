package archfixtures.servlet;

import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.support.StaticWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;

/** Isca: um segundo {@code DispatcherServlet}, registrado direto no contêiner. */
@Configuration(proxyBeanMethods = false)
public class SecondDispatcher {

  @Bean
  ServletContextInitializer second() {
    return servlets ->
        servlets
            .addServlet(
                "secondDispatcher", new DispatcherServlet(new StaticWebApplicationContext()))
            .addMapping("/v1/y/*");
  }
}
