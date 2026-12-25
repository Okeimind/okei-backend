package io.github.okeimind.sealing.signer;

/**
 * Registro das assinaturas, com uma operação só: gravar um objeto novo numa chave que ainda não
 * existe. O assinante não lê, não lista e não apaga.
 */
public interface SignatureLogPort {

  /**
   * Grava o objeto. O retorno sem exceção quer dizer que ele está gravado.
   *
   * @throws SignatureLogException se a chave já existe ou se a gravação falha
   */
  void putNew(String key, byte[] content);
}
