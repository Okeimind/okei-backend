package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.ExpiryNotGrantableException;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.iam.RequestedExpiry;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.jspecify.annotations.Nullable;

/**
 * Prazo de uma credencial nova: nunca passa do prazo de quem a cria ou rotaciona. Sem a regra, uma
 * credencial temporária emitiria outra sem prazo, e o prazo dela não limitaria nada.
 *
 * <p>O pedido que passa é recusado, e não encurtado: quem pede veria o prazo menor só quando a
 * integração parasse. A comparação é entre os dois instantes que ficam gravados, sem relógio.
 */
final class CredentialExpiryPolicy {

  private CredentialExpiryPolicy() {}

  /**
   * O prazo a gravar, na precisão do banco; nulo para a credencial sem prazo.
   *
   * @param creator quem pede, com o prazo que a autenticação leu do banco
   * @param requested o que o pedido traz
   * @param inherited prazo que vale sem pedido: o de quem cria, na criação, e o da credencial
   *     antiga, na rotação
   * @throws ExpiryNotGrantableException 403, se quem pede tem prazo e a nova passaria dele
   */
  static @Nullable Instant grant(
      RequestActor creator, RequestedExpiry requested, @Nullable Instant inherited) {
    Instant expiresAt =
        switch (requested) {
          case RequestedExpiry.Inherited none -> inherited;
          case RequestedExpiry.Never never -> null;
          case RequestedExpiry.At at -> at.instant().truncatedTo(ChronoUnit.MICROS);
        };
    Instant limit = creator.expiresAt();
    if (limit != null && (expiresAt == null || expiresAt.isAfter(limit))) {
      throw new ExpiryNotGrantableException();
    }
    return expiresAt;
  }
}
