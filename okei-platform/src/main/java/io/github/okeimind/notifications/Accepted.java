package io.github.okeimind.notifications;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Aceite da mensagem pelo provedor. Não quer dizer que ela foi entregue.
 *
 * @param providerMessageId identificador da mensagem no provedor, em ASCII visível, de 1 a 255
 *     caracteres; nunca traz o destino
 */
public record Accepted(String providerMessageId) {

  private static final Pattern VISIBLE_ASCII = Pattern.compile("[!-~]{1,255}");

  public Accepted {
    Objects.requireNonNull(providerMessageId, "providerMessageId");
    if (!VISIBLE_ASCII.matcher(providerMessageId).matches()) {
      throw new IllegalArgumentException(
          "the provider message id must have 1 to 255 visible ASCII characters");
    }
  }
}
