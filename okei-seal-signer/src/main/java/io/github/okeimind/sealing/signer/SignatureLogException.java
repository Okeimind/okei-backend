package io.github.okeimind.sealing.signer;

/** O objeto não foi gravado. Sem causa, sem a chave e sem o conteúdo. */
public final class SignatureLogException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public SignatureLogException() {
    super("signature log write failed");
  }
}
