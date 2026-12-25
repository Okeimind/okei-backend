package io.github.okeimind.testing;

import java.util.List;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;

/**
 * Esconde dos testes as credenciais da máquina: tira da configuração os arquivos de {@code
 * .okei-local/roles/} que o perfil {@code local} importa. Assim, um teste com esse perfil e sem
 * credenciais próprias falha também na máquina de quem o escreve, e não só no CI, onde a pasta não
 * existe.
 *
 * <p>O teste que usa o Compose de verdade declara {@link #USE_MACHINE_CREDENTIALS} nas propriedades
 * dele. As portas do {@code ports.env} continuam valendo: têm padrão e não são segredo.
 *
 * <p>Vale para todo {@code SpringApplication} dos testes do módulo, pelo {@code spring.factories}
 * deles. Roda depois da leitura dos arquivos e, com a mesma ordem, antes do {@code
 * LocalCredentialsCheck}, porque as classes de teste vêm primeiro no classpath. Na ordem inversa o
 * teste também falharia, com a variável sem valor no lugar da recusa.
 */
public final class MachineCredentialsFilter implements EnvironmentPostProcessor, Ordered {

  private static final String PROPERTY = "okei.test.machine-credentials";

  /** Propriedade do teste que lê as credenciais da máquina, porque usa o Compose dela. */
  public static final String USE_MACHINE_CREDENTIALS = PROPERTY + "=true";

  private static final String ROLE_FILES = ".okei-local/roles/";

  @Override
  public int getOrder() {
    return ConfigDataEnvironmentPostProcessor.ORDER + 1;
  }

  @Override
  public void postProcessEnvironment(
      ConfigurableEnvironment environment, SpringApplication application) {
    if (environment.getProperty(PROPERTY, Boolean.class, false)) {
      return;
    }
    MutablePropertySources sources = environment.getPropertySources();
    List<String> machine =
        sources.stream()
            .map(PropertySource::getName)
            .filter(name -> name.contains(ROLE_FILES))
            .toList();
    machine.forEach(sources::remove);
  }
}
