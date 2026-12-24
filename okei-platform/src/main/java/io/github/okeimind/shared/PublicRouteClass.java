package io.github.okeimind.shared;

/**
 * Classe de limite por endereço de uma rota pública dinâmica. Cada classe tem um balde próprio por
 * endereço, com o seu valor por minuto na configuração.
 */
public enum PublicRouteClass {
  /** Troca do token do link e conferência do código de uso único. */
  TOKEN_AND_OTP,
  /** Assinar. */
  SIGN,
  /** Validador, consulta por código. */
  VALIDATE_BY_CODE,
  /** Validador, envio de arquivo. */
  VALIDATE_BY_FILE
}
