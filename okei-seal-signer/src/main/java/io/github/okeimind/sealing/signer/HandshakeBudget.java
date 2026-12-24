package io.github.okeimind.sealing.signer;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Vagas de handshake. Nelas ainda não se sabe quem é o cliente, então o endereço de origem limita
 * quanto cada um ocupa, e as últimas vagas ficam só para os blocos do {@code seal}.
 */
final class HandshakeBudget {

  private final int total;
  private final int perAddress;
  private final int reserved;
  private final SealNetworks seal;
  private final Map<InetAddress, Integer> byAddress = new HashMap<>();
  private int taken;

  HandshakeBudget(OperationalLimits limits, SealNetworks seal) {
    this.total = limits.maxHandshakes();
    this.perAddress = limits.maxHandshakesPerAddress();
    this.reserved = limits.reservedHandshakes();
    this.seal = seal;
  }

  /** Toma uma vaga, que volta por {@link #leave}, ou diz por que não há. */
  synchronized Optional<HandshakeRefusal> enter(InetAddress source) {
    int own = byAddress.getOrDefault(source, 0);
    if (own >= perAddress) {
      return Optional.of(HandshakeRefusal.ADDRESS_LIMIT);
    }
    if (taken >= (seal.contains(source) ? total : total - reserved)) {
      return Optional.of(HandshakeRefusal.HANDSHAKE_LIMIT);
    }
    byAddress.put(source, own + 1);
    taken++;
    return Optional.empty();
  }

  synchronized void leave(InetAddress source) {
    byAddress.compute(source, (address, own) -> own == null || own == 1 ? null : own - 1);
    taken--;
  }
}
