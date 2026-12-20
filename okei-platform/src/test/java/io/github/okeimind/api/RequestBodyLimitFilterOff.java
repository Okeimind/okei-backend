package io.github.okeimind.api;

import io.github.okeimind.api.limits.RequestBodyLimitFilter;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;

/** Desliga o filtro do teto de corpo no contexto que a importa, e só nele. */
@TestConfiguration(proxyBeanMethods = false)
public class RequestBodyLimitFilterOff {

  @Bean
  static BeanPostProcessor requestBodyLimitFilterOff() {
    return new BeanPostProcessor() {
      @Override
      public Object postProcessAfterInitialization(Object bean, String name) {
        if (bean instanceof FilterRegistrationBean<?> registration
            && registration.getFilter() instanceof RequestBodyLimitFilter) {
          registration.setEnabled(false);
        }
        return bean;
      }
    };
  }
}
