package io.github.okeimind.files;

/**
 * Ambiente do tenant dono do objeto. É diferente de {@code okei.environment}, que diz onde a
 * aplicação roda.
 */
public enum StorageEnvironment {
  PRODUCTION("production"),
  SANDBOX("sandbox");

  private final String value;

  StorageEnvironment(String value) {
    this.value = value;
  }

  /** Valor gravado na coluna {@code environment}. */
  public String value() {
    return value;
  }

  /** Converte o valor da coluna {@code environment}. */
  public static StorageEnvironment fromValue(String value) {
    for (StorageEnvironment environment : values()) {
      if (environment.value.equals(value)) {
        return environment;
      }
    }
    throw new IllegalArgumentException("Unknown storage environment: " + value);
  }
}
