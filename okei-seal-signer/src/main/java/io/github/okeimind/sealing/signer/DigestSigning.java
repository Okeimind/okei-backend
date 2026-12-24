package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealAlgorithm;

/** Assinatura de um digest com a chave de selo do processo. */
@FunctionalInterface
interface DigestSigning {

  /** Devolve a assinatura, ou falha com uma exceção sem dado do pedido. */
  byte[] sign(SealAlgorithm algorithm, byte[] digest);
}
