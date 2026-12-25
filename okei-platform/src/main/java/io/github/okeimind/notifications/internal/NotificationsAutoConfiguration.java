package io.github.okeimind.notifications.internal;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

/** Montagem do módulo {@code notifications}. A guarda de ambiente existe em todos os papéis. */
@AutoConfiguration
public class NotificationsAutoConfiguration {

  /** Estático porque processa a fábrica e os outros beans, e roda antes deles. */
  @Bean
  static NotificationEnvironment notificationEnvironment() {
    return new NotificationEnvironment();
  }
}
