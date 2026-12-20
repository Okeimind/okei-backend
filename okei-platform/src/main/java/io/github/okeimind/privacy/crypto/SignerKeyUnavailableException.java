package io.github.okeimind.privacy.crypto;

/**
 * A chave do signatário não está disponível: foi destruída ou nunca existiu, ou a linha do keystore
 * não desembrulha (copiada para outro dono, conta ou ambiente). Nenhum resultado parcial é
 * devolvido. O motivo é fixo e a mensagem não traz dado pessoal nem o {@code key_ref}.
 */
public final class SignerKeyUnavailableException extends CryptoException {

  private static final long serialVersionUID = 1L;

  /** Motivo fixo da indisponibilidade. */
  public enum Reason {
    DESTROYED_OR_ABSENT,
    DOES_NOT_UNWRAP
  }

  private final Reason reason;

  SignerKeyUnavailableException(Reason reason) {
    super(
        reason == Reason.DESTROYED_OR_ABSENT
            ? "signer key is unavailable: destroyed or absent"
            : "signer key is unavailable: the keystore row does not unwrap");
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
