package io.github.okeimind.shared.adapters.worm;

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
 * Liga o {@link LocalWormAdapter} nos perfis {@code local} e {@code test}, só junto dos perfis que
 * gravam lápide ou checkpoint ({@code api}, {@code worker} e {@code seal}), com o diretório de
 * {@code okei.worm.local.directory}. No {@code validator} não há bean da WORM. O diretório é criado
 * na primeira gravação. Fora do modo local a inicialização é recusada pelo {@code
 * LocalEnvironmentGuard}, porque o adaptador é {@code @LocalAdapter}.
 *
 * <p>A propriedade aceita uma lista separada por vírgula ({@link #directory}): vale o primeiro
 * diretório cujo pai tem o {@code ports.env} do ambiente local, resolvido como caminho absoluto.
 * Assim a aplicação rodando na raiz do repositório e os testes rodando no diretório do módulo usam
 * a mesma WORM, a de {@code .okei-local/} da raiz.
 */
@AutoConfiguration
@Profile({"local", "test"})
@ConditionalOnProperty(prefix = "okei.worm.local", name = "directory")
public class LocalWormAutoConfiguration {

  /** Propriedade do diretório da WORM local. */
  public static final String PROPERTY = "okei.worm.local.directory";

  /** Arquivo que marca o diretório {@code .okei-local/} da raiz do repositório. */
  static final String LOCAL_MARKER = "ports.env";

  @Bean
  @Profile({"api", "worker", "seal"})
  LocalWormAdapter localWormAdapter(Environment environment) {
    return new LocalWormAdapter(directory(environment.getRequiredProperty(PROPERTY)));
  }

  /**
   * Diretório da WORM: com um só valor, ele mesmo; com uma lista, o primeiro cujo pai tem o {@code
   * ports.env}, ou o primeiro da lista se nenhum tiver. Sempre absoluto.
   */
  public static Path directory(String property) {
    List<Path> candidates =
        Arrays.stream(property.split(","))
            .map(String::strip)
            .filter(candidate -> !candidate.isEmpty())
            .map(candidate -> Path.of(candidate).toAbsolutePath().normalize())
            .toList();
    if (candidates.isEmpty()) {
      throw new IllegalStateException(PROPERTY + " must name a directory");
    }
    return candidates.stream()
        .filter(candidate -> candidate.getParent() != null)
        .filter(candidate -> Files.isRegularFile(candidate.getParent().resolve(LOCAL_MARKER)))
        .findFirst()
        .orElse(candidates.getFirst());
  }
}
