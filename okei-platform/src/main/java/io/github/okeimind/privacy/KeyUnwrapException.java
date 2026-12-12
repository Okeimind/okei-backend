package io.github.okeimind.privacy;

/**
 * A chave existe, mas não abre: a linha não confere com a AAD (chave, conta ou ambiente trocados),
 * foi embrulhada por outra KEK, ou a KEK não abre neste KMS.
 */
public final class KeyUnwrapException extends KeyMaterialException {

  private static final long serialVersionUID = 1L;

  /** O que não abriu. */
  public enum Stage {
    SIGNER_KEY,
    DATA_KEY
  }

  private final Stage stage;

  public KeyUnwrapException(Stage stage) {
    super(
        stage == Stage.SIGNER_KEY
            ? "signer key does not unwrap with its key_ref, account and environment"
            : "data key does not unwrap with this KMS");
    this.stage = stage;
  }

  public Stage stage() {
    return stage;
  }
}
