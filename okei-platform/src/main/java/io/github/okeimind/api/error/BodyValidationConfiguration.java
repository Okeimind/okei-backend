package io.github.okeimind.api.error;

import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.validation.MessageInterpolatorFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;

/**
 * Troca o {@code defaultValidator} do Spring Boot pelo {@link KeylessFieldValidator}, com o mesmo
 * interpolador de mensagens. O Spring MVC usa esse validador no {@code @Valid} do corpo e na
 * validação de método.
 */
@Configuration(proxyBeanMethods = false)
public class BodyValidationConfiguration {

  @Bean
  @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
  static KeylessFieldValidator defaultValidator(ApplicationContext context) {
    KeylessFieldValidator validator = new KeylessFieldValidator();
    validator.setMessageInterpolator(new MessageInterpolatorFactory(context).getObject());
    return validator;
  }
}
