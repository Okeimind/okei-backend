package io.github.okeimind.shared;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;

/**
 * Recusa a subida no perfil {@code local} quando falta uma credencial do papel, como num {@code
 * .okei-local/} de antes dos arquivos por papel. A mensagem cita as variáveis, o arquivo e o
 * comando que o grava.
 *
 * <p>Roda logo depois da leitura dos arquivos de configuração. Sem ela, a falta aparece mais tarde
 * e com outro nome: uma condição de configuração automática que falha, ou o banco que recusa a
 * senha do administrador.
 */
public final class LocalCredentialsCheck implements EnvironmentPostProcessor, Ordered {

  /** Variável citada sem valor padrão. As portas têm padrão e ficam de fora. */
  private static final Pattern CREDENTIAL = Pattern.compile("\\$\\{(OKEI_[A-Z0-9_]+)}");

  @Override
  public int getOrder() {
    return ConfigDataEnvironmentPostProcessor.ORDER + 1;
  }

  @Override
  public void postProcessEnvironment(
      ConfigurableEnvironment environment, SpringApplication application) {
    List<String> profiles = List.of(environment.getActiveProfiles());
    if (!profiles.contains("local") || !LocalEnvironmentGuard.isLocalMode(environment)) {
      return;
    }
    // Com o ops, quem recusa outro papel é a guarda dele.
    if (!profiles.contains("ops")) {
      LocalEnvironmentGuard.checkSingleRole(profiles);
    }
    Set<String> missing = missing(environment);
    if (!missing.isEmpty()) {
      String role = role(profiles);
      throw new MissingLocalCredentialsException(
          "Refusing to start: the local profile has no value for "
              + String.join(", ", missing)
              + ", which the "
              + role
              + " role reads from .okei-local/roles/"
              + role
              + ".env at the repository root. Run scripts/dev-credentials.sh to write the file; the"
              + " existing passwords do not change.");
    }
  }

  private static String role(List<String> profiles) {
    if (profiles.contains("ops")) {
      return "ops";
    }
    return profiles.stream()
        .filter(LocalEnvironmentGuard.ROLES::contains)
        .findFirst()
        .orElse("api");
  }

  private static Set<String> missing(ConfigurableEnvironment environment) {
    Set<String> missing = new TreeSet<>();
    for (PropertySource<?> source : environment.getPropertySources()) {
      if (source instanceof EnumerablePropertySource<?> properties) {
        for (String name : properties.getPropertyNames()) {
          Matcher matcher = CREDENTIAL.matcher(String.valueOf(properties.getProperty(name)));
          while (matcher.find()) {
            if (!environment.containsProperty(matcher.group(1))) {
              missing.add(matcher.group(1));
            }
          }
        }
      }
    }
    return missing;
  }
}
