package io.github.okeimind.shared;

/**
 * Exceção de uma dependência que pode só ter ficado ocupada ou fora do ar por um instante, e em que
 * repetir o pedido mais tarde pode dar certo.
 */
public interface TemporarilyUnavailable {

  boolean isTemporarilyUnavailable();
}
