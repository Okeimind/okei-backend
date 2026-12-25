package io.github.okeimind.shared.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.adapters.tsa.TestTls;
import io.github.okeimind.shared.outbound.OutboundException.Reason;
import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Portas aceitas, na leitura e de novo na conexão, e os cabeçalhos que o chamador não troca. */
class OutboundLimitsTest {

  private static final InetAddress STAND_IN = TestOutbound.address("127.0.0.1");

  @Test
  void port443IsApprovedAtTheConnection() throws Exception {
    OutboundGuard guard =
        new OutboundGuard(
            new OutboundRules(Set.of(443), 2048, false, false),
            host -> List.of(TestOutbound.address("93.184.216.34")),
            HostRule.any(),
            AddressPolicy.publicOnly());
    assertThat(guard.approve(TestTls.HOOKS_HOST, 443, false)).hasSize(1);
    for (int port : new int[] {0, 22, 80, 6379, 8443}) {
      assertThatThrownBy(() -> guard.approve(TestTls.HOOKS_HOST, port, false))
          .isInstanceOf(BlockedPortException.class)
          .hasMessage("port not allowed");
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {8443, 80, 22, 6379, 0})
  void portOutsideTheListIsRefusedByTheReader(int port) {
    OutboundClients clients = TestOutbound.outsideLocalMode().build();
    assertThatThrownBy(() -> Attempts.hook(clients, port))
        .isInstanceOfSatisfying(
            RefusedUrlException.class,
            e -> assertThat(e.reason()).isEqualTo(RefusedUrlException.Reason.PORT));
  }

  /**
   * A URL foi lida com uma lista que aceita a porta e chega a um cliente que só aceita a 443. Há um
   * receptor pronto na porta, e o cliente não consulta o DNS nem conecta.
   */
  @Test
  void portChangedAfterTheReadingIsRefusedAtTheConnection() {
    AtomicInteger lookups = new AtomicInteger();
    try (HookServer server = HookServer.https(HookServer.keepingAlive())) {
      TestOutbound outbound =
          TestOutbound.outsideLocalMode()
              .lookup(host -> {
                lookups.incrementAndGet();
                return List.of(STAND_IN);
              })
              .asPublic(STAND_IN)
              .tls(TestTls.get().client);
      OutboundUrl url = Attempts.hook(outbound.ports(server.port()).build(), server.port());
      try (OutboundHttp only443 = outbound.ports(443).build().webhook()) {
        Attempts.assertFails(only443, url, Reason.PORT);
      }
      assertThat(lookups).hasValue(0);
      assertThat(server.connections).hasValue(0);

      // Controle: com a porta na lista, o mesmo pedido chega.
      try (OutboundHttp listed = outbound.ports(server.port()).build().webhook()) {
        assertThat(listed.send(Attempts.post(url))).isEqualTo(200);
      }
      assertThat(server.connections).hasValue(1);
    }
  }

  /** Com o loopback liberado, a porta fora da lista vale só para nome que resolve para ele. */
  @Test
  void releasedLoopbackOpensOtherPortsOnlyOnTheLoopback() {
    OutboundClients clients =
        TestOutbound.localMode()
            .lookup(host -> List.of(TestOutbound.address("93.184.216.34")))
            .build();
    assertThat(clients.check(clients.read("https://receptor.test:18443/"))).hasValue(Reason.PORT);
    assertThat(clients.check(clients.read("https://receptor.test/"))).isEmpty();
    assertThat(clients.check(clients.read("http://localhost:18080/")))
        .hasValue(Reason.BLOCKED_ADDRESS);
    assertThat(clients.check(clients.read("http://localhost/"))).isPresent();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Host",
        "content-length",
        "Content-Type",
        "Transfer-Encoding",
        "Accept-Encoding",
        "User-Agent",
        "Connection",
        "Upgrade",
        "X Y",
        "X:Y",
        ""
      })
  void transportHeadersBelongToTheClient(String name) {
    OutboundUrl url =
        TestOutbound.outsideLocalMode().build().read("https://hooks.example.com/okei");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new OutboundPost(url, "application/json", Map.of(name, "x"), new byte[0]))
        .withMessage("header name not allowed");
  }

  @ParameterizedTest
  @ValueSource(strings = {"a\r\nX-Outro: b", "a\nb", "a\u0000", "é"})
  void headerValueWithControlOrNonAsciiIsRefusedWithoutRepeatingIt(String value) {
    OutboundUrl url =
        TestOutbound.outsideLocalMode().build().read("https://hooks.example.com/okei");
    assertThatIllegalArgumentException()
        .isThrownBy(
            () -> new OutboundPost(url, "application/json", Map.of("X-A", value), new byte[0]))
        .withMessage("header value not allowed");
  }
}
