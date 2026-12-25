package io.github.okeimind.sealing.signer;

/** Por que uma conexão caiu antes de o certificado do cliente ser aceito. */
enum HandshakeRefusal {
  /** Certificado de cliente, identidade ou versão do TLS. */
  TLS_REFUSED,
  /** O prazo do handshake acabou. */
  HANDSHAKE_TIMEOUT,
  /** Todas as vagas de handshake que a origem disputa estavam tomadas. */
  HANDSHAKE_LIMIT,
  /** O endereço de origem já tinha todas as vagas que cabem a ele. */
  ADDRESS_LIMIT,
  /** A conexão caiu sozinha. */
  CONNECTION_LOST,
  /** O processo não conseguiu atender, por exemplo por falta de threads. */
  NOT_ATTENDED
}
