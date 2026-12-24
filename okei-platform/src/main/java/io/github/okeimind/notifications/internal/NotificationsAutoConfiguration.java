package io.github.okeimind.notifications.internal;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

/** Montagem do módulo {@code notifications}. A guarda de ambiente existe em todos os papéis. */
@AutoConfiguration
public class NotificationsAutoConfiguration {

  /** Estático porque é {@code BeanFactoryPostProcessor} e roda antes dos outros beans. */
  @Bean
  static NotificationEnvironment notificationEnvironment() {
    return new NotificationEnvironment();
  }
}
