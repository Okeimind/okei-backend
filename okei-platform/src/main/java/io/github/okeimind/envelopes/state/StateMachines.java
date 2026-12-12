package io.github.okeimind.envelopes.state;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** As quatro máquinas de estado e a cascata do envelope. */
public final class StateMachines {

  /**
   * Envelope: {@code in_progress} vai a {@code concluding}, {@code refused}, {@code expired} ou
   * {@code canceled}; {@code concluding} só vai a {@code completed}, sem cancelamento nem
   * expiração.
   */
  public static final StateMachine<EnvelopeStatus> ENVELOPE =
      new StateMachine<>(
          "envelope",
          EnvelopeStatus.class,
          Map.of(
              EnvelopeStatus.IN_PROGRESS,
              Set.of(
                  EnvelopeStatus.CONCLUDING,
                  EnvelopeStatus.REFUSED,
                  EnvelopeStatus.EXPIRED,
                  EnvelopeStatus.CANCELED),
              EnvelopeStatus.CONCLUDING,
              Set.of(EnvelopeStatus.COMPLETED)));

  /**
   * Documento: {@code pending} vai a {@code sealing} ou {@code no_final}; {@code sealing} vai a
   * {@code completed}.
   */
  public static final StateMachine<DocumentStatus> DOCUMENT =
      new StateMachine<>(
          "document",
          DocumentStatus.class,
          Map.of(
              DocumentStatus.PENDING,
              Set.of(DocumentStatus.SEALING, DocumentStatus.NO_FINAL),
              DocumentStatus.SEALING,
              Set.of(DocumentStatus.COMPLETED)));

  /**
   * Signatário: {@code pending} vai a {@code viewed}, {@code signed}, {@code refused} ou {@code
   * canceled}; {@code viewed} vai a {@code signed}, {@code refused} ou {@code canceled}.
   */
  public static final StateMachine<SignerStatus> SIGNER =
      new StateMachine<>(
          "signer",
          SignerStatus.class,
          Map.of(
              SignerStatus.PENDING,
              Set.of(
                  SignerStatus.VIEWED,
                  SignerStatus.SIGNED,
                  SignerStatus.REFUSED,
                  SignerStatus.CANCELED),
              SignerStatus.VIEWED,
              Set.of(SignerStatus.SIGNED, SignerStatus.REFUSED, SignerStatus.CANCELED)));

  /**
   * Link: {@code active} vai a {@code blocked}, {@code replaced}, {@code read_only} ou {@code
   * inactive}; {@code blocked} volta a {@code active} ou vai a {@code replaced} ou {@code
   * inactive}; {@code read_only} vai a {@code inactive}.
   */
  public static final StateMachine<SigningLinkStatus> SIGNING_LINK =
      new StateMachine<>(
          "signing_link",
          SigningLinkStatus.class,
          Map.of(
              SigningLinkStatus.ACTIVE,
              Set.of(
                  SigningLinkStatus.BLOCKED,
                  SigningLinkStatus.REPLACED,
                  SigningLinkStatus.READ_ONLY,
                  SigningLinkStatus.INACTIVE),
              SigningLinkStatus.BLOCKED,
              Set.of(
                  SigningLinkStatus.ACTIVE, SigningLinkStatus.REPLACED, SigningLinkStatus.INACTIVE),
              SigningLinkStatus.READ_ONLY,
              Set.of(SigningLinkStatus.INACTIVE)));

  private static final EnvelopeCascade TERMINATION =
      new EnvelopeCascade(
          Set.of(SignerStatus.PENDING, SignerStatus.VIEWED),
          SignerStatus.CANCELED,
          Set.of(DocumentStatus.PENDING),
          DocumentStatus.NO_FINAL);

  private StateMachines() {}

  /**
   * Cascata do envelope que vai a {@code target}: em {@code refused}, {@code expired} e {@code
   * canceled}, o signatário que não assinou vai a {@code canceled} e o documento vai a {@code
   * no_final}. Nos outros estados, nenhuma.
   */
  public static Optional<EnvelopeCascade> cascadeOf(EnvelopeStatus target) {
    return switch (target) {
      case REFUSED, EXPIRED, CANCELED -> Optional.of(TERMINATION);
      case IN_PROGRESS, CONCLUDING, COMPLETED -> Optional.empty();
    };
  }
}
