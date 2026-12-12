package io.github.okeimind.shared.adapters.worm;

import java.nio.file.Path;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Liga o {@link LocalWormAdapter} nos perfis {@code local} e {@code test}, só junto dos perfis que
 * gravam lápide ou checkpoint ({@code api}, {@code worker} e {@code seal}), com o diretório de
 * {@code okei.worm.local.directory}. No {@code validator} não há bean da WORM. O diretório é criado
 * na primeira gravação. Fora do modo local a inicialização é recusada pelo {@code
 * LocalEnvironmentGuard}, porque o adaptador é {@code @LocalAdapter}.
 */
@AutoConfiguration
@Profile({"local", "test"})
@ConditionalOnProperty(prefix = "okei.worm.local", name = "directory")
public class LocalWormAutoConfiguration {

  @Bean
  @Profile({"api", "worker", "seal"})
  LocalWormAdapter localWormAdapter(Environment environment) {
    return new LocalWormAdapter(
        Path.of(environment.getRequiredProperty("okei.worm.local.directory")));
  }
}
