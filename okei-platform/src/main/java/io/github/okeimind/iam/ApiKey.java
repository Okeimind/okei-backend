package io.github.okeimind.iam;

/**
 * Chave de API inteira, com o prefixo do ambiente, o {@code key_id} e o segredo. Só existe na
 * criação da credencial: o banco guarda o hash do segredo, nunca a chave.
 *
 * <p>O {@link #toString()} não mostra a chave. Para ler o valor, chame {@link #reveal()}. A classe
 * não redefine {@code equals}: comparar chave é trabalho do comparador de tempo constante.
 */
public final class ApiKey {

  private final String value;

  private ApiKey(String value) {
    this.value = value;
  }

  /** Cria a chave a partir do texto montado pelo gerador. */
  public static ApiKey of(String value) {
    if (value == null || value.isEmpty()) {
      throw new IllegalArgumentException("api key must not be empty");
    }
    return new ApiKey(value);
  }

  /** Texto da chave, para entregar uma única vez a quem pediu a credencial. */
  public String reveal() {
    return value;
  }

  @Override
  public String toString() {
    return "ApiKey[redacted]";
  }
}
