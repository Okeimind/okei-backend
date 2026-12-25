package io.github.okeimind.notifications;

/**
 * Recusa definitiva: o provedor não aceita o destino, ou o conteúdo está fora do que o canal pode
 * levar. Não tem mensagem, causa nem exceção suprimida, porque a do provedor costuma repetir o
 * destino.
 */
public final class NotificationRejectedException extends RuntimeException {

  public NotificationRejectedException() {
    super(null, null, false, true);
  }
}
