package io.github.okeimind.api;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * Tetos da API, na propriedade {@code okei.api}.
 *
 * @param maxRequestBody teto do corpo de toda requisição da {@code /v1}; acima dele a resposta é
 *     413 {@code payload_too_large}, antes da autenticação. O mesmo valor limita o parser JSON
 * @param maxErrorFields teto de itens na lista {@code fields} de uma resposta de erro; acima dele a
 *     lista é cortada e sai {@code fields_truncated: true}
 */
@ConfigurationProperties("okei.api")
public record ApiLimits(
    @DefaultValue("256KB") DataSize maxRequestBody, @DefaultValue("20") int maxErrorFields) {

  public ApiLimits {
    if (maxRequestBody.toBytes() < 1) {
      throw new IllegalArgumentException("okei.api.max-request-body must be positive");
    }
    if (maxErrorFields < 1) {
      throw new IllegalArgumentException("okei.api.max-error-fields must be positive");
    }
  }

  /** Os valores padrão. */
  public static ApiLimits defaults() {
    return new ApiLimits(DataSize.ofKilobytes(256), 20);
  }
}
