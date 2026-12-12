package io.github.okeimind.privacy.adapters.kms;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Liga o {@link LocalKmsAdapter} nos perfis {@code local} e {@code test}, só junto dos perfis que
 * usam o keystore ({@code api}, {@code worker} e {@code seal}). O caminho vem de {@value
 * LocalKmsAdapter#PROPERTY}, uma lista separada por vírgula; vale o primeiro arquivo que existe, e
 * sem nenhum a subida é recusada. Fora do modo local a inicialização é recusada pelo {@code
 * LocalEnvironmentGuard}, porque o adaptador é {@code @LocalAdapter}.
 */
@AutoConfiguration
@Profile({"local", "test"})
@ConditionalOnProperty(name = LocalKmsAdapter.PROPERTY)
public class LocalKmsAutoConfiguration {

  @Bean
  @Profile({"api", "worker", "seal"})
  LocalKmsAdapter localKmsAdapter(Environment environment) {
    List<Path> candidates =
        Arrays.stream(environment.getRequiredProperty(LocalKmsAdapter.PROPERTY).split(","))
            .map(String::strip)
            .filter(candidate -> !candidate.isEmpty())
            .map(Path::of)
            .toList();
    Path chosen =
        candidates.stream()
            .filter(Files::exists)
            .findFirst()
            .orElse(candidates.isEmpty() ? Path.of("missing") : candidates.getFirst());
    return LocalKmsAdapter.fromFile(chosen);
  }
}
