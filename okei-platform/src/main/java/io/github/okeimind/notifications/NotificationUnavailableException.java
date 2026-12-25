package io.github.okeimind.notifications;

/**
 * Provedor fora do ar, lento ou com falha que não decide o envio. Não tem mensagem, causa nem
 * exceção suprimida, porque a do provedor costuma repetir o destino.
 */
public final class NotificationUnavailableException extends RuntimeException {

  public NotificationUnavailableException() {
    super(null, null, false, true);
  }
}
