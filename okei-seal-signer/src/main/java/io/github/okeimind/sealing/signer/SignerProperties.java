package io.github.okeimind.sealing.signer;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Configuração do processo. Cada propriedade vem da propriedade do sistema e, sem ela, da variável
 * de ambiente com o mesmo nome em maiúsculas e {@code _} no lugar de {@code .} e {@code -}. Nenhum
 * erro daqui mostra o valor lido.
 */
public final class SignerProperties {

  private final Function<String, String> source;

  private SignerProperties(Function<String, String> source) {
    this.source = source;
  }

  /** Propriedades do sistema e variáveis de ambiente do processo. */
  public static SignerProperties system() {
    return from(System::getProperty, System.getenv());
  }

  /** Valores fixos, para teste. */
  public static SignerProperties of(Map<String, String> values) {
    return new SignerProperties(Map.copyOf(values)::get);
  }

  static SignerProperties from(
      Function<String, String> systemProperties, Map<String, String> variables) {
    return new SignerProperties(name -> {
      String value = systemProperties.apply(name);
      return value != null ? value : variables.get(variableName(name));
    });
  }

  static String variableName(String property) {
    return property.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
  }

  /** Valor sem alteração; vazio se a propriedade não existe ou está em branco. */
  Optional<String> optional(String name) {
    return Optional.ofNullable(source.apply(name)).filter(value -> !value.isBlank());
  }

  String required(String name) {
    return optional(name).orElseThrow(() -> new StartupRefusedException(name + " is required"));
  }

  Path requiredPath(String name) {
    return path(name, required(name));
  }

  Optional<Path> optionalPath(String name) {
    return optional(name).map(value -> path(name, value));
  }

  /** Inteiro positivo de até 9 dígitos. */
  int positive(String name, int defaultValue) {
    Optional<String> value = optional(name);
    if (value.isEmpty()) {
      return defaultValue;
    }
    int number = value.get().matches("[0-9]{1,9}") ? Integer.parseInt(value.get()) : 0;
    if (number == 0) {
      throw new StartupRefusedException(name + " must be a positive integer");
    }
    return number;
  }

  private static Path path(String name, String value) {
    try {
      return Path.of(value);
    } catch (InvalidPathException e) {
      throw new StartupRefusedException(name + " is not a valid path");
    }
  }
}
