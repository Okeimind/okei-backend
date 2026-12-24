package io.github.okeimind.shared.outbound;

import java.time.Duration;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * Configuração da saída HTTP ({@code okei.outbound.*}).
 *
 * @param attemptTimeout prazo total de uma tentativa: DNS, conexão, TLS, envio e leitura
 * @param connectTimeout prazo de conexão com cada endereço do nome, dentro do prazo total
 * @param maxResponseSize quanto do corpo da resposta é lido antes de fechar a conexão
 * @param maxHeaderSize tamanho máximo do cabeçalho da resposta, somados nomes e valores
 * @param maxHeaders quantidade máxima de cabeçalhos da resposta
 * @param maxUrlLength comprimento máximo da URL
 * @param ports portas aceitas nos webhooks, fora do loopback liberado; as da TSA vêm da URL dela
 * @param allowLoopback libera {@code 127.0.0.0/8} e {@code ::1}; só no modo local
 */
@ConfigurationProperties("okei.outbound")
public record OutboundProperties(
    @DefaultValue("10s") Duration attemptTimeout,
    @DefaultValue("3s") Duration connectTimeout,
    @DefaultValue("64KB") DataSize maxResponseSize,
    @DefaultValue("16KB") DataSize maxHeaderSize,
    @DefaultValue("100") int maxHeaders,
    @DefaultValue("2048") int maxUrlLength,
    @DefaultValue("443") Set<Integer> ports,
    @DefaultValue("false") boolean allowLoopback) {

  /** Teto dos limites de tamanho: a leitura fica em memória. */
  private static final long MAX_SIZE = 16L * 1024 * 1024;

  public OutboundProperties {
    ports = Set.copyOf(ports);
    requirePositive(attemptTimeout, "okei.outbound.attempt-timeout");
    requirePositive(connectTimeout, "okei.outbound.connect-timeout");
    requireSize(maxResponseSize, "okei.outbound.max-response-size");
    requireSize(maxHeaderSize, "okei.outbound.max-header-size");
    if (maxHeaders < 1) {
      throw new IllegalArgumentException("okei.outbound.max-headers must be positive");
    }
  }

  /** Regras da leitura da URL e da conexão. */
  public OutboundRules rules(boolean localMode) {
    return new OutboundRules(ports, maxUrlLength, localMode, allowLoopback);
  }

  private static void requirePositive(@Nullable Duration value, String name) {
    if (value == null || value.toMillis() < 1) {
      throw new IllegalArgumentException(name + " must be at least 1 ms");
    }
  }

  private static void requireSize(@Nullable DataSize value, String name) {
    if (value == null || value.toBytes() < 1 || value.toBytes() > MAX_SIZE) {
      throw new IllegalArgumentException(name + " must be between 1 byte and 16 MB");
    }
  }
}
