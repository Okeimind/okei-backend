package io.github.okeimind.api.error;

import org.jspecify.annotations.Nullable;
import tools.jackson.core.exc.StreamConstraintsException;

/**
 * Reconhece a segunda barreira do teto de corpo: o parser JSON recusando o documento acima do
 * {@code maxDocumentLength}, que vira o mesmo 413 do filtro.
 */
final class PayloadTooLarge {

  /** Início da mensagem do Jackson quando o documento passa do {@code maxDocumentLength}. */
  private static final String DOCUMENT_LENGTH = "Document length";

  private PayloadTooLarge() {}

  /** A falha é o parser recusando o documento acima do {@code maxDocumentLength}. */
  static boolean isDocumentTooLong(@Nullable Throwable error) {
    Throwable current = error;
    for (int depth = 0; current != null && depth < 16; depth++) {
      if (current instanceof StreamConstraintsException constraint) {
        String message = constraint.getOriginalMessage();
        return message != null && message.startsWith(DOCUMENT_LENGTH);
      }
      current = current.getCause();
    }
    return false;
  }
}
