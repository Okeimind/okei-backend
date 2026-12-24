package archfixtures.servlet;

import jakarta.servlet.http.HttpServlet;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Isca: servlet registrado por um bean do Spring Boot, sob a {@code /v1}. */
@Configuration(proxyBeanMethods = false)
public class RegisteredServlet {

  @Bean
  ServletRegistrationBean<HttpServlet> probe() {
    ServletRegistrationBean<HttpServlet> bean =
        new ServletRegistrationBean<>(new HttpServlet() {}, "/v1/x/*");
    bean.setName("probeServlet");
    return bean;
  }
}
