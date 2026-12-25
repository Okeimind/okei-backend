package io.github.okeimind.api.ratelimit;

import io.github.okeimind.shared.PublicRouteClass;

/**
 * Classes de balde. Cada uma tem o seu mapa de baldes locais, com o seu teto de chaves, e o seu
 * rótulo nas métricas e no sinal de log. O mapa separado impede que a chave escolhida por quem
 * ataca (um endereço, um {@code key_id} inventado) ocupe o lugar das credenciais.
 */
enum BucketClass {
  /** Credencial que autenticou. */
  CREDENTIAL("credential", WhenFull.UNLIMITED),
  /** Troca do token e conferência do OTP, por endereço. */
  PUBLIC_TOKEN_OTP("public_token_otp", WhenFull.UNLIMITED),
  /** Assinar, por endereço. */
  PUBLIC_SIGN("public_sign", WhenFull.UNLIMITED),
  /** Validador por código, por endereço. */
  PUBLIC_VALIDATOR_CODE("public_validator_code", WhenFull.OVERFLOW),
  /** Validador por envio de arquivo, por endereço. */
  PUBLIC_VALIDATOR_FILE("public_validator_file", WhenFull.OVERFLOW),
  /** Falha de autenticação, por endereço. */
  AUTH_FAILURE_IP("auth_failure_ip", WhenFull.OVERFLOW),
  /** Falha de autenticação, por {@code key_id} apresentado. */
  AUTH_FAILURE_KEY_ID("auth_failure_key_id", WhenFull.OVERFLOW);

  /**
   * O que acontece com a chave nova quando o mapa local da classe está no teto, com o endereço IPv4
   * novo acima do teto de linhas novas por minuto e com o IPv6 nessa situação cujo bloco de 48 bits
   * não tem lugar no mapa de blocos.
   */
  enum WhenFull {
    /** A requisição segue sem limite: recusar tiraria a API ou a assinatura de quem é legítimo. */
    UNLIMITED,
    /** A chave nova gasta do balde de transbordo da classe, um por instância. */
    OVERFLOW
  }

  private final String label;
  private final WhenFull whenFull;

  BucketClass(String label, WhenFull whenFull) {
    this.label = label;
    this.whenFull = whenFull;
  }

  /** A classe de balde de uma classe de rota pública. */
  static BucketClass of(PublicRouteClass routeClass) {
    return switch (routeClass) {
      case TOKEN_AND_OTP -> PUBLIC_TOKEN_OTP;
      case SIGN -> PUBLIC_SIGN;
      case VALIDATE_BY_CODE -> PUBLIC_VALIDATOR_CODE;
      case VALIDATE_BY_FILE -> PUBLIC_VALIDATOR_FILE;
    };
  }

  /** Rótulo da métrica e do sinal. */
  String label() {
    return label;
  }

  WhenFull whenFull() {
    return whenFull;
  }
}
