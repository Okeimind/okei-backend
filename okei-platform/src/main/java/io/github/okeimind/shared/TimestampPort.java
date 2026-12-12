package io.github.okeimind.shared;

import eu.europa.esig.dss.spi.x509.tsp.TSPSource;
import java.util.Set;

/**
 * Porta do carimbo do tempo RFC 3161. Pede o carimbo de um resumo à TSA configurada para o ambiente
 * e confere tudo o que a TSA devolve antes de entregar o carimbo: assinatura, cadeia até uma âncora
 * de confiança do ambiente, uso estendido {@code timeStamping} crítico e validade do certificado da
 * TSA no {@code genTime}, algoritmo e resumo, nonce, estado da resposta, política aceita e desvio
 * do {@code genTime} em relação ao relógio da aplicação.
 *
 * <p>A porta recebe só o resumo, nunca o documento. Não repete o pedido por conta própria: a falha
 * repetível ({@link TimestampUnavailableException}) volta para quem chama, que decide o retry (por
 * exemplo pela fila de jobs). Toda falha é uma {@link TimestampException}.
 *
 * <p>A porta recusa a chamada feita com transação do banco ativa na thread ({@link
 * TimestampCalledInTransactionException}), antes de abrir conexão. É segura para uso concorrente.
 */
public interface TimestampPort {

  /** Algoritmos de resumo aceitos, nos nomes do JCA. */
  Set<String> SUPPORTED_DIGEST_ALGORITHMS = Set.of("SHA-256", "SHA-384", "SHA-512");

  /**
   * Pede e confere o carimbo do resumo.
   *
   * @param environment ambiente cuja TSA, âncoras e credenciais valem para o pedido
   * @param digestAlgorithm {@code SHA-256}, {@code SHA-384} ou {@code SHA-512}; outro valor é
   *     recusado antes de abrir conexão
   * @param digest resumo do conteúdo, com o tamanho do algoritmo
   * @return o carimbo conferido
   * @throws TimestampException em qualquer falha
   */
  TimestampResult timestamp(
      TimestampEnvironment environment, String digestAlgorithm, byte[] digest);

  /**
   * {@code TSPSource} do DSS para o ambiente, para o selo PAdES. Delega a {@link #timestamp}: o
   * mesmo pedido, as mesmas conferências, as mesmas exceções e a mesma métrica.
   */
  TSPSource tspSource(TimestampEnvironment environment);
}
