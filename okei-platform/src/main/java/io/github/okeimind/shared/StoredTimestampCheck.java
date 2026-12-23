package io.github.okeimind.shared;

import java.util.Optional;

/**
 * Conferência de um carimbo do tempo já recebido e guardado, sem rede: assinatura do token, ligação
 * do certificado da TSA ao atributo assinado, uso estendido {@code timeStamping} crítico e validade
 * do certificado no {@code genTime}, cadeia até uma âncora de confiança do ambiente no {@code
 * genTime} (sem revogação) e resumo carimbado. Usa as mesmas âncoras da {@link TimestampPort} do
 * ambiente; um carimbo de um ambiente não confere com as âncoras do outro.
 *
 * <p>Não pede carimbo, não muda a {@link TimestampPort} e não abre conexão. Segura para uso
 * concorrente.
 */
public interface StoredTimestampCheck {

  /**
   * Confere o token guardado.
   *
   * @param environment ambiente cujas âncoras de confiança valem
   * @param token {@code TimeStampToken} em DER
   * @param sha256Digest o SHA-256 que o token deve carimbar
   * @return vazio quando o token confere; senão o motivo, no conjunto fechado da porta: {@code
   *     no_token}, {@code invalid_signature}, {@code invalid_tsa_certificate}, {@code
   *     untrusted_tsa} ou {@code message_imprint_mismatch}
   */
  Optional<InvalidTimestampException.Reason> check(
      TimestampEnvironment environment, byte[] token, byte[] sha256Digest);
}
