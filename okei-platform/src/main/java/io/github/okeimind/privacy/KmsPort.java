package io.github.okeimind.privacy;

/**
 * KMS que gera e desembrulha a KEK de dados do keystore. A chave mestra fica dentro do KMS: nenhum
 * método a devolve.
 *
 * <p>O contexto entra como AAD do embrulho e liga a KEK à versão dela: a forma embrulhada só abre
 * com o mesmo contexto e no mesmo KMS. O adaptador do provedor chega com a configuração de
 * produção; no modo local vale o adaptador de {@code privacy.adapters.kms}.
 */
public interface KmsPort {

  /**
   * Gera uma KEK de dados de 32 bytes e devolve a forma em claro e a embrulhada pela chave mestra.
   *
   * @throws KmsException se o KMS não responde
   */
  GeneratedDataKey generateDataKey(byte[] context);

  /**
   * Desembrulha a KEK de dados.
   *
   * @return os 32 bytes da KEK; quem recebe zera o array depois do uso
   * @throws KmsException se o embrulho não confere com o contexto ou com a chave mestra
   */
  byte[] unwrapDataKey(byte[] wrappedDataKey, byte[] context);
}
