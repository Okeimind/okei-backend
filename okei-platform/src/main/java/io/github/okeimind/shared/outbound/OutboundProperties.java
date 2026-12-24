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
 * @param maxLookups consultas de DNS simultâneas dos webhooks
 * @param maxConnections conexões abertas dos webhooks; cada destino usa no máximo a metade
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
    @DefaultValue("32") int maxLookups,
    @DefaultValue("128") int maxConnections,
    @DefaultValue("64KB") DataSize maxResponseSize,
    @DefaultValue("16KB") DataSize maxHeaderSize,
    @DefaultValue("100") int maxHeaders,
    @DefaultValue("2048") int maxUrlLength,
    @DefaultValue("443") Set<Integer> ports,
    @DefaultValue("false") boolean allowLoopback) {

  /** Teto dos dois prazos fora do modo local: uma entrega tem 10 s por tentativa. */
  private static final Duration MAX_ATTEMPT_TIMEOUT = Duration.ofSeconds(10);

  /** Teto dos limites de tamanho: a leitura fica em memória. */
  private static final long MAX_SIZE = 16L * 1024 * 1024;

  public OutboundProperties {
    ports = Set.copyOf(ports);
    requirePositive(attemptTimeout, "okei.outbound.attempt-timeout");
    requirePositive(connectTimeout, "okei.outbound.connect-timeout");
    Ceilings.requireCountable("okei.outbound.attempt-timeout", attemptTimeout);
    Ceilings.requireCountable("okei.outbound.connect-timeout", connectTimeout);
    if (maxLookups < 1) {
      throw new IllegalArgumentException("okei.outbound.max-lookups must be positive");
    }
    if (maxConnections < 2) {
      throw new IllegalArgumentException("okei.outbound.max-connections must be at least 2");
    }
    requireSize(maxResponseSize, "okei.outbound.max-response-size");
    requireSize(maxHeaderSize, "okei.outbound.max-header-size");
    if (maxHeaders < 1) {
      throw new IllegalArgumentException("okei.outbound.max-headers must be positive");
    }
  }

  /**
   * Regras da leitura da URL e da conexão.
   *
   * @throws IllegalStateException fora do modo local, se um prazo ou um recurso passa do teto
   */
  public OutboundRules rules(boolean localMode) {
    if (!localMode) {
      Ceilings.require("okei.outbound.attempt-timeout", attemptTimeout, MAX_ATTEMPT_TIMEOUT);
      Ceilings.require("okei.outbound.connect-timeout", connectTimeout, MAX_ATTEMPT_TIMEOUT);
      Ceilings.require("okei.outbound.max-lookups", maxLookups, Ceilings.MAX_LOOKUPS);
      Ceilings.require("okei.outbound.max-connections", maxConnections, Ceilings.MAX_CONNECTIONS);
    }
    return new OutboundRules(ports, maxUrlLength, localMode, allowLoopback);
  }

  private static void requirePositive(@Nullable Duration value, String name) {
    if (value == null || value.compareTo(Duration.ofMillis(1)) < 0) {
      throw new IllegalArgumentException(name + " must be at least 1 ms");
    }
  }

  private static void requireSize(@Nullable DataSize value, String name) {
    if (value == null || value.toBytes() < 1 || value.toBytes() > MAX_SIZE) {
      throw new IllegalArgumentException(name + " must be between 1 byte and 16 MB");
    }
  }
}
