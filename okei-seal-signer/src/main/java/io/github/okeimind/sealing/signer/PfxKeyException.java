package io.github.okeimind.sealing.signer;

/** Falha do KMS da KEK do PFX. Sem causa e sem dado do pedido. */
public final class PfxKeyException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public PfxKeyException() {
    super("PFX data key unwrap failed");
  }
}
