package io.github.okeimind.privacy.crypto;

/**
 * Entrada recusada antes de cifrar, sem buscar a chave e sem alocar o buffer de saída: valor acima
 * do limite configurado, imagem vazia ou texto que não é UTF-8 válido (surrogate sem par).
 */
public final class CryptoInputRejectedException extends CryptoException {

  private static final long serialVersionUID = 1L;

  /** Motivo da recusa. */
  public enum Reason {
    TOO_LARGE,
    EMPTY,
    INVALID_TEXT
  }

  private final Reason reason;

  CryptoInputRejectedException(Reason reason) {
    super(
        switch (reason) {
          case TOO_LARGE -> "input above the configured limit";
          case EMPTY -> "empty input";
          case INVALID_TEXT -> "input is not valid unicode text";
        });
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
