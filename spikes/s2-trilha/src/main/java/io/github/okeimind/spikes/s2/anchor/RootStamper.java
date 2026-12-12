package io.github.okeimind.spikes.s2.anchor;

/**
 * Pede a uma TSA o carimbo RFC 3161 de um checkpoint. Desde a parte 2b, os dados carimbados são os
 * 32 bytes do {@code checkpoint_hash} do cabeçalho; na parte 1 eram os da raiz.
 */
@FunctionalInterface
public interface RootStamper {

  /**
   * Carimba os dados. O message imprint do pedido é {@code SHA-256(dados)}.
   *
   * @return o {@code TimeStampToken} em DER (CMS SignedData)
   */
  byte[] stamp(byte[] data);
}
