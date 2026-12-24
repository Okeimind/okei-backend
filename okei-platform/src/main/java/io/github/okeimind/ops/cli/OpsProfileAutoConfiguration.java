package io.github.okeimind.ops.cli;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

/**
 * A guarda do perfil {@code ops}, na lista geral de configurações automáticas e na da ferramenta:
 * com o perfil ativo, recusa a subida junto de outro perfil de papel ou fora da ferramenta.
 */
@AutoConfiguration
@Profile("ops")
public class OpsProfileAutoConfiguration {

  /** Estático porque é {@code BeanFactoryPostProcessor} e roda antes dos outros beans. */
  @Bean
  static OpsProfileGuard opsProfileGuard() {
    return new OpsProfileGuard();
  }
}
