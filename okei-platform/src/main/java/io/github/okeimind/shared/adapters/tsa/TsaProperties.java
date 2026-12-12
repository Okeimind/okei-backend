package io.github.okeimind.shared.adapters.tsa;

import java.time.Duration;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * Configuração da TSA ({@code okei.tsa.*}). Os valores gerais valem para os dois ambientes; URL,
 * âncoras de confiança, credenciais e política aceita são por ambiente, em {@code
 * okei.tsa.production.*} e {@code okei.tsa.sandbox.*}.
 *
 * <p>A URL fica como texto e é lida pelo adaptador, para que nenhuma mensagem de erro de conversão
 * repita o valor configurado.
 *
 * @param maxSkew desvio aceito entre o {@code genTime} e o relógio da aplicação, nos dois sentidos
 * @param connectTimeout prazo para abrir a conexão
 * @param readTimeout prazo para a resposta inteira chegar, depois de aberta a conexão
 * @param maxResponseSize tamanho máximo da resposta; acima dele a leitura é cortada
 * @param maxRetryAfter teto do {@code Retry-After} repassado na exceção de indisponibilidade
 * @param production TSA do ambiente {@code production}
 * @param sandbox TSA do ambiente {@code sandbox}
 */
@ConfigurationProperties("okei.tsa")
public record TsaProperties(
    @DefaultValue("5m") Duration maxSkew,
    @DefaultValue("5s") Duration connectTimeout,
    @DefaultValue("10s") Duration readTimeout,
    @DefaultValue("256KB") DataSize maxResponseSize,
    @DefaultValue("10m") Duration maxRetryAfter,
    @Nullable Endpoint production,
    @Nullable Endpoint sandbox) {

  public TsaProperties {
    requirePositive(maxSkew, "okei.tsa.max-skew");
    requirePositive(connectTimeout, "okei.tsa.connect-timeout");
    requirePositive(readTimeout, "okei.tsa.read-timeout");
    requirePositive(maxRetryAfter, "okei.tsa.max-retry-after");
    if (maxResponseSize == null
        || maxResponseSize.toBytes() < 1
        || maxResponseSize.toBytes() > Integer.MAX_VALUE - 8) {
      throw new IllegalArgumentException(
          "okei.tsa.max-response-size must be between 1 byte and 2 GB");
    }
  }

  /**
   * TSA de um ambiente.
   *
   * @param url endereço da TSA; {@code https}, salvo {@code http} no loopback nos ambientes local e
   *     de teste
   * @param trustAnchors certificados das âncoras de confiança, em PEM, por endereço de recurso do
   *     Spring ({@code classpath:}, {@code file:}); com o prefixo {@code optional:}, o arquivo que
   *     não existe é ignorado
   * @param username usuário do HTTP Basic, opcional
   * @param password senha do HTTP Basic, obrigatória com o usuário
   * @param acceptedPolicy OID da política aceita no carimbo, opcional
   */
  public record Endpoint(
      @Nullable String url,
      @Nullable List<String> trustAnchors,
      @Nullable String username,
      @Nullable String password,
      @Nullable String acceptedPolicy) {

    public Endpoint {
      trustAnchors = trustAnchors == null ? List.of() : List.copyOf(trustAnchors);
    }

    /** Sem a URL, a senha e o usuário. */
    @Override
    public String toString() {
      return "Endpoint[url=(hidden), trustAnchors="
          + trustAnchors
          + ", username="
          + (username == null ? "(none)" : "(hidden)")
          + ", password="
          + (password == null ? "(none)" : "(hidden)")
          + ", acceptedPolicy="
          + acceptedPolicy
          + "]";
    }
  }

  private static void requirePositive(@Nullable Duration value, String name) {
    if (value == null || value.isNegative() || value.isZero()) {
      throw new IllegalArgumentException(name + " must be positive");
    }
  }
}
