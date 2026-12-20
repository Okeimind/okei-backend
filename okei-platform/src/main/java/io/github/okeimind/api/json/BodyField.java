package io.github.okeimind.api.json;

/**
 * Campo do corpo recusado pela leitura estrita.
 *
 * @param path caminho do campo, como veio do cliente ({@code items[1].label}); quem o responde
 *     passa antes pelo {@link FieldNames}
 * @param reason {@link #UNKNOWN}, {@link #DUPLICATE} ou {@link #INVALID_FORMAT}
 */
public record BodyField(String path, String reason) {

  /** Campo que o tipo do corpo não declara. */
  public static final String UNKNOWN = "unknown_field";

  /** Nome repetido no mesmo objeto. */
  public static final String DUPLICATE = "duplicate_field";

  /** Valor de tipo errado, fração em campo inteiro ou número fora da faixa do tipo. */
  public static final String INVALID_FORMAT = "invalid_format";
}
