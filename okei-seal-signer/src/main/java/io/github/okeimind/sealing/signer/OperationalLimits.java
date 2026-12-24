package io.github.okeimind.sealing.signer;

/**
 * Tempos e limite de conexões do processo.
 *
 * @param readTimeoutMillis prazo total do handshake e da leitura do pedido
 * @param logTimeoutMillis espera pela gravação do registro
 * @param maxConnections conexões atendidas ao mesmo tempo
 */
record OperationalLimits(int readTimeoutMillis, int logTimeoutMillis, int maxConnections) {

  static final String READ_TIMEOUT = "okei.signer.read-timeout-ms";
  static final String LOG_TIMEOUT = "okei.signer.log-timeout-ms";
  static final String MAX_CONNECTIONS = "okei.signer.max-connections";

  static final int DEFAULT_TIMEOUT_MILLIS = 5_000;
  static final int MAX_TIMEOUT_MILLIS = 30_000;
  static final int DEFAULT_CONNECTIONS = 32;
  static final int MAX_CONNECTIONS_CEILING = 256;

  /** Lê os valores e, fora do modo local, confere os tetos. */
  static OperationalLimits from(SignerProperties properties, Deployment deployment) {
    return new OperationalLimits(
        read(properties, deployment, READ_TIMEOUT, DEFAULT_TIMEOUT_MILLIS, MAX_TIMEOUT_MILLIS),
        read(properties, deployment, LOG_TIMEOUT, DEFAULT_TIMEOUT_MILLIS, MAX_TIMEOUT_MILLIS),
        read(
            properties, deployment, MAX_CONNECTIONS, DEFAULT_CONNECTIONS, MAX_CONNECTIONS_CEILING));
  }

  private static int read(
      SignerProperties properties,
      Deployment deployment,
      String name,
      int defaultValue,
      int ceiling) {
    int value = properties.positive(name, defaultValue);
    if (deployment != Deployment.LOCAL && value > ceiling) {
      throw new StartupRefusedException(name + " is above the ceiling of " + ceiling);
    }
    return value;
  }
}
