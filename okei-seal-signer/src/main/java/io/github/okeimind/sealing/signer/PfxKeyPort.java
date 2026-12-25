package io.github.okeimind.sealing.signer;

/**
 * KMS visto pelo assinante, com uma operação só: decifrar a chave de dados do pacote do PFX pela
 * KEK do PFX. Só a identidade do {@code seal-signer} tem essa permissão no provedor.
 */
public interface PfxKeyPort {

  /**
   * Decifra a chave de dados. Quem recebe zera o array depois do uso.
   *
   * @param wrappedDataKey a chave de dados embrulhada, como está no pacote
   * @param context o contexto com que ela foi embrulhada (ambiente e serial do certificado)
   * @throws PfxKeyException se o KMS recusa ou falha
   */
  byte[] unwrapDataKey(byte[] wrappedDataKey, byte[] context);
}
