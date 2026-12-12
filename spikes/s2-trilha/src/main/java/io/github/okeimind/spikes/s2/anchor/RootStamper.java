package io.github.okeimind.spikes.s2.anchor;

/** Pede a uma TSA o carimbo RFC 3161 da raiz de um checkpoint. */
@FunctionalInterface
public interface RootStamper {

  /**
   * Carimba a raiz. O message imprint do pedido é {@code SHA-256(raiz)}: os dados carimbados são os
   * 32 bytes da raiz.
   *
   * @return o {@code TimeStampToken} em DER (CMS SignedData)
   */
  byte[] stamp(byte[] root);
}
