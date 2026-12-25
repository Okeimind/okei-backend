package io.github.okeimind.sealing.signer;

/**
 * Embrulha a chave de dados na montagem do pacote do PFX. Só a ferramenta que monta o pacote usa; o
 * serviço só decifra, pela {@link PfxKeyPort}.
 */
@FunctionalInterface
public interface DataKeyWrapper {

  /** Embrulha a chave pela KEK do PFX. Quem implementa não guarda o array recebido. */
  byte[] wrapDataKey(byte[] dataKey, byte[] context);
}
