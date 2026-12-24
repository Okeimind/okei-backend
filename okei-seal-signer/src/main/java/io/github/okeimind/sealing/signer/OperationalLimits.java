package io.github.okeimind.sealing.signer;

/**
 * Tempos e limites de conexões do processo.
 *
 * @param handshakeTimeoutMillis prazo do handshake, contado da conexão aceita
 * @param readTimeoutMillis prazo total da leitura do pedido
 * @param logTimeoutMillis espera pela gravação do registro
 * @param maxHandshakes handshakes ao mesmo tempo
 * @param maxHandshakesPerAddress handshakes ao mesmo tempo de uma origem: um endereço IPv4 ou um
 *     /64 em IPv6
 * @param reservedHandshakes parte de {@code maxHandshakes} que só o {@code seal} usa
 * @param maxConnections conexões autenticadas ao mesmo tempo
 */
record OperationalLimits(
    int handshakeTimeoutMillis,
    int readTimeoutMillis,
    int logTimeoutMillis,
    int maxHandshakes,
    int maxHandshakesPerAddress,
    int reservedHandshakes,
    int maxConnections) {

  /** Uma propriedade com o valor padrão e o teto. */
  enum Setting {
    HANDSHAKE_TIMEOUT("okei.signer.handshake-timeout-ms", 2_000, 5_000),
    READ_TIMEOUT("okei.signer.read-timeout-ms", 5_000, 30_000),
    LOG_TIMEOUT("okei.signer.log-timeout-ms", 5_000, 30_000),
    MAX_HANDSHAKES("okei.signer.max-handshakes", 32, 256),
    MAX_HANDSHAKES_PER_ADDRESS("okei.signer.max-handshakes-per-address", 4, 32),
    RESERVED_HANDSHAKES("okei.signer.reserved-handshakes", 4, 64),
    MAX_CONNECTIONS("okei.signer.max-connections", 16, 256);

    final String property;
    final int defaultValue;
    final int ceiling;

    Setting(String property, int defaultValue, int ceiling) {
      this.property = property;
      this.defaultValue = defaultValue;
      this.ceiling = ceiling;
    }

    private int read(SignerProperties properties, Deployment deployment) {
      int value = properties.positive(property, defaultValue);
      if (deployment != Deployment.LOCAL && value > ceiling) {
        throw new StartupRefusedException(property + " is above the ceiling of " + ceiling);
      }
      return value;
    }
  }

  /** Lê os valores e, fora do modo local, confere os tetos. */
  static OperationalLimits from(SignerProperties properties, Deployment deployment) {
    OperationalLimits limits =
        new OperationalLimits(
            Setting.HANDSHAKE_TIMEOUT.read(properties, deployment),
            Setting.READ_TIMEOUT.read(properties, deployment),
            Setting.LOG_TIMEOUT.read(properties, deployment),
            Setting.MAX_HANDSHAKES.read(properties, deployment),
            Setting.MAX_HANDSHAKES_PER_ADDRESS.read(properties, deployment),
            Setting.RESERVED_HANDSHAKES.read(properties, deployment),
            Setting.MAX_CONNECTIONS.read(properties, deployment));
    if (limits.reservedHandshakes >= limits.maxHandshakes) {
      throw new StartupRefusedException(
          Setting.RESERVED_HANDSHAKES.property
              + " must be below "
              + Setting.MAX_HANDSHAKES.property);
    }
    return limits;
  }
}
