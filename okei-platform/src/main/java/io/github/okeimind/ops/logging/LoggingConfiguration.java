package io.github.okeimind.ops.logging;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Instala, na subida, o {@link UncaughtExceptionLogger} como handler padrão de exceção não tratada,
 * depois que o log JSON já está configurado.
 */
@Configuration(proxyBeanMethods = false)
public class LoggingConfiguration {

  @Bean
  public SmartInitializingSingleton uncaughtExceptionLogging() {
    return UncaughtExceptionLogger::install;
  }
}
