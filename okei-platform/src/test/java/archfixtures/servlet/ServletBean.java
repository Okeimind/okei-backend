package archfixtures.servlet;

import jakarta.servlet.Servlet;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.DispatcherServlet;

/** Isca: o Spring Boot registra todo bean do tipo {@code Servlet}, no caminho do nome dele. */
@Configuration(proxyBeanMethods = false)
public class ServletBean {

  @Bean
  Servlet plain() {
    return new DispatcherServlet();
  }
}
