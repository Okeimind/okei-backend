package io.github.okeimind.sealing.signer;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

/**
 * UUID versão 7 (RFC 9562): 48 bits de milissegundos do instante recebido e 74 bits aleatórios. A
 * ordem entre ids do mesmo milissegundo não é garantida, e o registro não depende dela.
 */
final class UuidV7 {

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final long VERSION = 0x7000L;
  private static final long VARIANT = 0b10L << 62;

  private UuidV7() {}

  static UUID at(Instant instant) {
    long most = instant.toEpochMilli() << 16 | VERSION | RANDOM.nextInt(1 << 12);
    long least = VARIANT | RANDOM.nextLong() >>> 2;
    return new UUID(most, least);
  }
}
