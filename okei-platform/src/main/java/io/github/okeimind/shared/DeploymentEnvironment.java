package io.github.okeimind.shared;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.core.env.Environment;

/**
 * Onde a aplicação roda, pelo valor de {@value #PROPERTY}, em lista fechada. É diferente do
 * ambiente do tenant ({@code production} ou {@code sandbox}).
 *
 * <p>O valor precisa ser igual a um dos nomes, sem maiúscula nem espaço sobrando. Outro texto é
 * recusado em vez de contar como um ambiente qualquer: um {@code INTEGRATION} aceito assim
 * liberaria fora de hora o que a integração recusa.
 */
public enum DeploymentEnvironment {
  LOCAL,
  TEST,
  /** Roda fora do modo local, só com dados fictícios e sem provedor real de mensagens. */
  INTEGRATION,
  STAGING,
  PRODUCTION;

  public static final String PROPERTY = "okei.environment";

  /** O nome aceito na propriedade. */
  public String value() {
    return name().toLowerCase(Locale.ROOT);
  }

  /**
   * O ambiente da propriedade, ou vazio se ela não existe ou está em branco.
   *
   * @throws IllegalStateException se o valor não está na lista; a mensagem não o repete
   */
  public static Optional<DeploymentEnvironment> of(Environment environment) {
    return of(environment.getProperty(PROPERTY));
  }

  static Optional<DeploymentEnvironment> of(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    for (DeploymentEnvironment known : values()) {
      if (known.value().equals(value)) {
        return Optional.of(known);
      }
    }
    throw new IllegalStateException(
        "Refusing to start: "
            + PROPERTY
            + " must be exactly one of "
            + Arrays.stream(values())
                .map(DeploymentEnvironment::value)
                .collect(Collectors.joining(", "))
            + ", in lower case and without spaces.");
  }
}
