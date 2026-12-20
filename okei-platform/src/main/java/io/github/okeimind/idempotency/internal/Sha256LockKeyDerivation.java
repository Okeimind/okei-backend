package io.github.okeimind.idempotency.internal;

import java.nio.ByteBuffer;

/**
 * SHA-256 de um prefixo fixo de domínio e do {@link RecordKey} (ambiente, tipo e id do dono,
 * método, modelo da rota e chave), truncado nos primeiros 64 bits.
 */
public final class Sha256LockKeyDerivation implements LockKeyDerivation {

  static final String DOMAIN = "okei/idempotency/advisory-lock/v1";

  @Override
  public long derive(RecordKey key) {
    byte[] digest =
        Digests.sha256(
            DOMAIN,
            key.environment(),
            key.owner().type(),
            key.owner().id().toString(),
            key.method(),
            key.route(),
            key.key().value());
    return ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
  }
}
