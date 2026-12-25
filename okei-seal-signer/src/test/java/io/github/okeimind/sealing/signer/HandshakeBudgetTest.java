package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** A quem cada handshake conta no limite por origem, que é de 4 por padrão. */
class HandshakeBudgetTest {

  private final HandshakeBudget budget =
      new HandshakeBudget(
          OperationalLimits.from(SignerProperties.of(Map.of()), Deployment.OTHER),
          SealNetworks.from(SignerProperties.of(Map.of()), Deployment.LOCAL));

  private Optional<HandshakeRefusal> enter(String source) {
    return budget.enter(InetAddress.ofLiteral(source));
  }

  @Test
  void theAddressesOfAnIpv6NetworkShareTheLimit() {
    for (String source :
        List.of("2001:db8::1", "2001:db8::2", "2001:db8::ffff:0:3", "2001:db8:0:0:8000::4")) {
      assertThat(enter(source)).isEmpty();
    }

    assertThat(enter("2001:db8::5")).contains(HandshakeRefusal.ADDRESS_LIMIT);
    assertThat(enter("2001:db8:0:1::1")).isEmpty();

    // A vaga volta para o /64, seja qual for o endereço que a devolve.
    budget.leave(InetAddress.ofLiteral("2001:db8::1"));
    assertThat(enter("2001:db8::5")).isEmpty();
    assertThat(enter("2001:db8::6")).contains(HandshakeRefusal.ADDRESS_LIMIT);
  }

  @Test
  void anIpv4MappedAddressSharesTheLimitOfTheIpv4() throws Exception {
    for (int i = 0; i < 4; i++) {
      assertThat(budget.enter(SourceAddresses.mapped("192.0.2.1"))).isEmpty();
    }

    assertThat(enter("192.0.2.1")).contains(HandshakeRefusal.ADDRESS_LIMIT);
    // Cada IPv4 conta sozinho, também quando vem mapeado.
    assertThat(budget.enter(SourceAddresses.mapped("192.0.2.2"))).isEmpty();
    assertThat(enter("192.0.2.3")).isEmpty();
  }
}
