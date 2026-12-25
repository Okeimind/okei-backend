package io.github.okeimind.sealing.signer;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Vagas de handshake. Nelas ainda não se sabe quem é o cliente, então a origem ({@link
 * SourceAddress#counted}) limita quanto cada um ocupa, e as últimas vagas ficam só para os blocos
 * do {@code seal}.
 */
final class HandshakeBudget {

  private final int total;
  private final int perAddress;
  private final int perSealAddress;
  private final int reserved;
  private final SealNetworks seal;
  private final Map<InetAddress, Integer> byOrigin = new HashMap<>();
  private int taken;

  HandshakeBudget(OperationalLimits limits, SealNetworks seal) {
    this.total = limits.maxHandshakes();
    this.perAddress = limits.maxHandshakesPerAddress();
    this.perSealAddress = limits.maxHandshakesPerSealAddress();
    this.reserved = limits.reservedHandshakes();
    this.seal = seal;
  }

  /** Toma uma vaga, que volta por {@link #leave}, ou diz por que não há. */
  synchronized Optional<HandshakeRefusal> enter(InetAddress source) {
    boolean fromSeal = seal.contains(source);
    InetAddress counted = SourceAddress.counted(source);
    int own = byOrigin.getOrDefault(counted, 0);
    if (own >= (fromSeal ? perSealAddress : perAddress)) {
      return Optional.of(HandshakeRefusal.ADDRESS_LIMIT);
    }
    if (taken >= (fromSeal ? total : total - reserved)) {
      return Optional.of(HandshakeRefusal.HANDSHAKE_LIMIT);
    }
    byOrigin.put(counted, own + 1);
    taken++;
    return Optional.empty();
  }

  synchronized void leave(InetAddress source) {
    byOrigin.compute(
        SourceAddress.counted(source), (origin, own) -> own == null || own == 1 ? null : own - 1);
    taken--;
  }
}
