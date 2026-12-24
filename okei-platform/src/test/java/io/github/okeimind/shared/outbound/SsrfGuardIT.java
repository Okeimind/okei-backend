package io.github.okeimind.shared.outbound;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.adapters.tsa.TestTls;
import io.github.okeimind.shared.outbound.OutboundException.Reason;
import java.net.InetAddress;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Ataques de rebinding e de redirecionamento pelo cliente real, contra receptores do próprio teste.
 * O {@code 127.0.0.1} faz o papel do endereço público e o {@code ::1}, que a política real recusa,
 * o do interno. A prova é o contador de conexões do receptor interno.
 */
class SsrfGuardIT {

  private static final InetAddress STAND_IN = TestOutbound.address("127.0.0.1");
  private static final InetAddress INTERNAL = TestOutbound.address("::1");
  private static final int ATTEMPTS = 1000;

  private static final String CLOSE =
      "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n";

  private static TestOutbound outbound(HostLookup lookup, Integer... ports) {
    return TestOutbound.outsideLocalMode()
        .ports(ports)
        .lookup(lookup)
        .asPublic(STAND_IN)
        .tls(TestTls.get().client);
  }

  /**
   * DNS com TTL 0 que alterna o endereço a cada consulta. O receptor fecha cada conexão, e todo
   * pedido resolve o nome de novo: metade chega ao endereço aprovado, metade é recusada, e o
   * interno não recebe nenhuma conexão.
   */
  @Test
  void aThousandAttemptsOverAnAlternatingDnsNeverReachTheInternalAddress() {
    AtomicInteger lookups = new AtomicInteger();
    try (HookServer approved = HookServer.https(HookServer.closing(CLOSE));
        HookServer internal = HookServer.https("::1", approved.port(), HookServer.closing(CLOSE))) {
      OutboundClients clients =
          outbound(
                  host -> List.of(lookups.getAndIncrement() % 2 == 0 ? STAND_IN : INTERNAL),
                  approved.port())
              .build();
      OutboundUrl url = Attempts.hook(clients, approved.port());
      int delivered = 0;
      Map<Reason, Integer> failures = new EnumMap<>(Reason.class);
      try (OutboundHttp http = clients.webhook()) {
        for (int i = 0; i < ATTEMPTS; i++) {
          try {
            assertThat(http.send(Attempts.post(url))).isEqualTo(200);
            delivered++;
          } catch (OutboundException e) {
            failures.merge(e.reason(), 1, Integer::sum);
          }
        }
      }
      assertThat(internal.connections).hasValue(0);
      assertThat(lookups).hasValue(ATTEMPTS);
      assertThat(delivered).isEqualTo(ATTEMPTS / 2);
      assertThat(approved.connections).hasValue(ATTEMPTS / 2);
      assertThat(failures).containsExactly(Map.entry(Reason.BLOCKED_ADDRESS, ATTEMPTS / 2));
    }
  }

  /** Controle: com o endereço interno aprovado, o receptor interno recebe e conta a conexão. */
  @Test
  void theInternalReceiverCountsAConnectionWhenTheAddressIsApproved() {
    try (HookServer internal = HookServer.https("::1", 0, HookServer.closing(CLOSE))) {
      OutboundClients clients =
          outbound(host -> List.of(INTERNAL), internal.port()).asPublic(INTERNAL).build();
      try (OutboundHttp http = clients.webhook()) {
        assertThat(http.send(Attempts.post(Attempts.hook(clients, internal.port()))))
            .isEqualTo(200);
      }
      assertThat(internal.connections).hasValue(1);
    }
  }

  /** O nome que só resolve para dentro, em cada faixa, nunca abre conexão. */
  @ParameterizedTest
  @ValueSource(strings = {"::1", "169.254.169.254", "fd00:ec2::254", "10.0.0.1", "::ffff:0:7f00:1"})
  void aNameThatResolvesToAnInternalAddressIsRefused(String address) {
    try (HookServer internal = HookServer.https("::1", 0, HookServer.closing(CLOSE))) {
      OutboundClients clients =
          outbound(host -> List.of(TestOutbound.address(address)), internal.port()).build();
      try (OutboundHttp http = clients.webhook()) {
        Attempts.assertFails(http, Attempts.hook(clients, internal.port()), Reason.BLOCKED_ADDRESS);
      }
      assertThat(internal.connections).hasValue(0);
    }
  }

  /** Destinos de redirecionamento, todos com um receptor pronto que não recebe conexão. */
  enum Target {
    INTERNAL_ADDRESS,
    OTHER_PORT,
    PLAIN_HTTP,
    OTHER_PUBLIC_HOST,
    RELATIVE_PATH
  }

  @ParameterizedTest
  @EnumSource(Target.class)
  void redirectOpensNoSecondConnection(Target target) {
    for (int status : new int[] {301, 302, 303, 307, 308}) {
      AtomicInteger lookups = new AtomicInteger();
      try (HookServer first = HookServer.https(HookServer.keepingAlive());
          HookServer internal = HookServer.https("::1", first.port(), HookServer.keepingAlive());
          HookServer other = HookServer.https(HookServer.keepingAlive());
          HookServer plain = HookServer.http(HookServer.keepingAlive())) {
        String location =
            switch (target) {
              case INTERNAL_ADDRESS -> "https://[::1]:" + first.port() + "/";
              case OTHER_PORT -> "https://" + TestTls.HOOKS_HOST + ":" + other.port() + "/";
              case PLAIN_HTTP -> "http://" + TestTls.HOOKS_HOST + ":" + plain.port() + "/";
              case OTHER_PUBLIC_HOST ->
                  "https://" + TestTls.REBINDING_HOST + ":" + other.port() + "/";
              case RELATIVE_PATH -> "/outro";
            };
        first.script(
            HookServer.closing(
                "HTTP/1.1 "
                    + status
                    + " x\r\nLocation: "
                    + location
                    + "\r\nContent-Length: 0\r\n\r\n"));
        // Todas as portas de destino estão na lista: quem segura a segunda conexão é o cliente.
        OutboundClients clients =
            outbound(
                    host -> {
                      lookups.incrementAndGet();
                      return List.of(STAND_IN);
                    },
                    first.port(),
                    other.port(),
                    plain.port())
                .build();
        try (OutboundHttp http = clients.webhook()) {
          OutboundException failure = Attempts.failure(http, Attempts.hook(clients, first.port()));
          assertThat(failure.reason()).isEqualTo(Reason.REDIRECT);
          assertThat(failure.status()).hasValue(status);
          assertThat(failure).hasMessage("outbound attempt failed: redirect " + status);
        }
        assertThat(lookups).hasValue(1);
        assertThat(first.connections).hasValue(1);
        assertThat(first.requests).hasSize(1);
        assertThat(internal.connections).hasValue(0);
        assertThat(other.connections).hasValue(0);
        assertThat(plain.connections).hasValue(0);
      }
    }
  }
}
