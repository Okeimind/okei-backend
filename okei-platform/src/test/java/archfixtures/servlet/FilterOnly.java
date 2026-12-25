package archfixtures.servlet;

import jakarta.servlet.Filter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Controle: filtro não é servlet, embora o registro dele seja um inicializador do contêiner. */
@Configuration(proxyBeanMethods = false)
public class FilterOnly {

  @Bean
  FilterRegistrationBean<Filter> filter() {
    return new FilterRegistrationBean<>((request, response, chain) -> {});
  }
}
