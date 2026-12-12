package io.github.okeimind.spikes.s2.worm;

/** Tentativa de sobrescrever ou remover um objeto do {@link WormStore}. */
public final class WormViolationException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  WormViolationException(String message) {
    super(message);
  }
}
