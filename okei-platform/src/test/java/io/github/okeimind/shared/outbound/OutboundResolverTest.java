package io.github.okeimind.shared.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.adapters.tsa.TestTls;
import io.github.okeimind.shared.outbound.OutboundException.Reason;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.AbstractList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Resolução e conexão: quais endereços a guarda aprova e para onde o cliente conecta. O {@code
 * 127.0.0.1} faz o papel do endereço público, e o {@code ::1}, recusado pela política real, o do
 * interno, com um receptor em cada um na mesma porta.
 */
class OutboundResolverTest {

  private static final InetAddress PUBLIC_IPV4 = TestOutbound.address("93.184.216.34");
  private static final InetAddress PUBLIC_IPV6 =
      TestOutbound.address("2606:2800:220:1:248:1893:25c8:1946");
  private static final InetAddress STAND_IN = TestOutbound.address("127.0.0.1");
  private static final InetAddress INTERNAL = TestOutbound.address("::1");
  private static final String HOST = TestTls.HOOKS_HOST;

  private static OutboundGuard guard(HostRule hosts, InetAddress... answer) {
    return new OutboundGuard(
        new OutboundRules(Set.of(443), 2048, false, false),
        host -> List.of(answer),
        hosts,
        AddressPolicy.publicOnly());
  }

  private static TestOutbound outbound(int port, HostLookup lookup) {
    return TestOutbound.outsideLocalMode()
        .ports(port)
        .lookup(lookup)
        .asPublic(STAND_IN)
        .tls(TestTls.get().client);
  }

  @Test
  void onlyApprovedAddressesInTheAnswerAreAllReturned() throws Exception {
    assertThat(guard(HostRule.any(), PUBLIC_IPV6, PUBLIC_IPV4).approve(HOST, 443, false))
        .containsExactly(PUBLIC_IPV6, PUBLIC_IPV4);
  }

  @ParameterizedTest
  @ValueSource(strings = {"10.0.0.1", "169.254.169.254", "::1", "fd00:ec2::254", "168.63.129.16"})
  void anyRefusedAddressInTheAnswerRefusesItWhole(String internal) {
    InetAddress refused = TestOutbound.address(internal);
    for (InetAddress[] answer :
        new InetAddress[][] {
          {refused},
          {PUBLIC_IPV4, refused},
          {refused, PUBLIC_IPV4},
          {PUBLIC_IPV4, refused, PUBLIC_IPV6}
        }) {
      assertThatThrownBy(() -> guard(HostRule.any(), answer).approve(HOST, 443, false))
          .isInstanceOf(BlockedAddressException.class)
          .hasMessage("address not approved")
          .hasNoCause();
    }
  }

  /** Até 16 endereços passam; o 17º recusa a resposta inteira. */
  @Test
  void answerWithTooManyAddressesIsRefusedWhole() throws Exception {
    InetAddress[] most = Collections.nCopies(16, PUBLIC_IPV4).toArray(InetAddress[]::new);
    InetAddress[] tooMany = Collections.nCopies(17, PUBLIC_IPV4).toArray(InetAddress[]::new);
    assertThat(guard(HostRule.any(), most).approve(HOST, 443, false)).hasSize(16);
    assertThatThrownBy(() -> guard(HostRule.any(), tooMany).approve(HOST, 443, false))
        .isInstanceOf(BlockedAddressException.class);
  }

  @Test
  void answerWithTooManyAddressesOpensNoConnection() {
    try (HookServer server = HookServer.https(HookServer.keepingAlive())) {
      OutboundClients clients =
          outbound(server.port(), host -> Collections.nCopies(17, STAND_IN)).build();
      try (OutboundHttp http = clients.webhook()) {
        Attempts.assertFails(http, Attempts.hook(clients, server.port()), Reason.BLOCKED_ADDRESS);
      }
      assertThat(server.connections).hasValue(0);
    }
  }

  /** A lista que muda a cada leitura: o endereço devolvido é o que foi conferido. */
  @Test
  void theReturnedAnswerIsACopyOfTheOneChecked() throws Exception {
    AtomicInteger reads = new AtomicInteger();
    List<InetAddress> changing =
        new AbstractList<>() {
          @Override
          public InetAddress get(int index) {
            return reads.getAndIncrement() == 0 ? PUBLIC_IPV4 : INTERNAL;
          }

          @Override
          public int size() {
            return 1;
          }
        };
    OutboundGuard guard =
        new OutboundGuard(
            new OutboundRules(Set.of(443), 2048, false, false),
            host -> changing,
            HostRule.any(),
            AddressPolicy.publicOnly());
    assertThat(guard.approve(HOST, 443, false)).containsExactly(PUBLIC_IPV4);
  }

  @Test
  void nameThatDoesNotResolveOrResolvesToNothingFailsWithoutTheName() {
    assertThatThrownBy(() -> guard(HostRule.any()).approve(HOST, 443, false))
        .isInstanceOf(UnknownHostException.class)
        .hasMessage("name not resolved");
    OutboundGuard unknown =
        new OutboundGuard(
            new OutboundRules(Set.of(443), 2048, false, false),
            host -> {
              throw new UnknownHostException(host);
            },
            HostRule.any(),
            AddressPolicy.publicOnly());
    assertThatThrownBy(() -> unknown.approve(HOST, 443, false))
        .isInstanceOf(UnknownHostException.class)
        .hasMessage("name not resolved")
        .hasNoCause();
  }

  /** O ponto de extensão da lista de nomes: recusa antes do DNS e soma com a política. */
  @Test
  void hostRuleIsCheckedBeforeTheLookupAndDoesNotReplaceTheAddressPolicy() throws Exception {
    AtomicInteger lookups = new AtomicInteger();
    OutboundClients clients =
        TestOutbound.outsideLocalMode()
            .lookup(host -> {
              lookups.incrementAndGet();
              return List.of(host.equals(HOST) ? PUBLIC_IPV4 : INTERNAL);
            })
            .build();
    OutboundClients restricted = clients.restrictedTo(host -> !host.equals("other.example.com"));

    assertThat(restricted.check(clients.read("https://other.example.com/")))
        .hasValue(Reason.BLOCKED_ADDRESS);
    assertThat(lookups).hasValue(0);
    assertThat(restricted.check(clients.read("https://" + HOST + "/"))).isEmpty();
    assertThat(restricted.check(clients.read("https://internal.example.com/")))
        .hasValue(Reason.BLOCKED_ADDRESS);
  }

  /** Trocar a lista de portas mantém a lista de nomes e a política de endereços. */
  @Test
  void clientsOnOtherPortsKeepTheHostRuleAndTheAddressPolicy() {
    AtomicInteger lookups = new AtomicInteger();
    OutboundClients restricted =
        TestOutbound.outsideLocalMode()
            .lookup(host -> {
              lookups.incrementAndGet();
              return List.of(host.equals(HOST) ? PUBLIC_IPV4 : INTERNAL);
            })
            .build()
            .restrictedTo(host -> !host.equals("other.example.com"));
    OutboundUrl allowed = restricted.readConfigured("https://" + HOST + ":8443/");
    OutboundClients onItsPort = restricted.onPortsOf(List.of(allowed));

    assertThat(onItsPort.check(restricted.readConfigured("https://other.example.com:8443/")))
        .hasValue(Reason.BLOCKED_ADDRESS);
    assertThat(lookups).hasValue(0);
    assertThat(onItsPort.check(allowed)).isEmpty();
    assertThat(onItsPort.check(restricted.readConfigured("https://internal.example.com:8443/")))
        .hasValue(Reason.BLOCKED_ADDRESS);
  }

  /** O endereço conferido é o usado: a segunda consulta, que daria o interno, não acontece. */
  @Test
  void theConnectionUsesTheCheckedAnswerWithoutAnotherLookup() {
    AtomicInteger lookups = new AtomicInteger();
    try (HookServer approved = HookServer.https(HookServer.keepingAlive());
        HookServer internal = HookServer.https("::1", approved.port(), HookServer.keepingAlive())) {
      OutboundClients clients =
          outbound(
                  approved.port(),
                  host -> List.of(lookups.getAndIncrement() == 0 ? STAND_IN : INTERNAL))
              .build();
      try (OutboundHttp http = clients.webhook()) {
        assertThat(http.send(Attempts.post(Attempts.hook(clients, approved.port()))))
            .isEqualTo(200);
      }
      assertThat(lookups).hasValue(1);
      assertThat(approved.connections).hasValue(1);
      assertThat(internal.connections).hasValue(0);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void mixedAnswerConnectsToNeitherAddress(boolean publicFirst) {
    try (HookServer approved = HookServer.https(HookServer.keepingAlive());
        HookServer internal = HookServer.https("::1", approved.port(), HookServer.keepingAlive())) {
      List<InetAddress> answer =
          publicFirst ? List.of(STAND_IN, INTERNAL) : List.of(INTERNAL, STAND_IN);
      OutboundClients clients = outbound(approved.port(), host -> answer).build();
      try (OutboundHttp http = clients.webhook()) {
        Attempts.assertFails(http, Attempts.hook(clients, approved.port()), Reason.BLOCKED_ADDRESS);
      }
      assertThat(approved.connections).hasValue(0);
      assertThat(internal.connections).hasValue(0);
    }
  }

  /** Dois endereços aprovados, o primeiro sem ninguém ouvindo: o cliente tenta o segundo. */
  @Test
  void everyApprovedAddressIsTried() {
    try (HookServer server = HookServer.https(HookServer.keepingAlive())) {
      OutboundClients clients =
          outbound(server.port(), host -> List.of(INTERNAL, STAND_IN))
              .asPublic(INTERNAL, STAND_IN)
              .build();
      try (OutboundHttp http = clients.webhook()) {
        assertThat(http.send(Attempts.post(Attempts.hook(clients, server.port())))).isEqualTo(200);
      }
      assertThat(server.connections).hasValue(1);
    }
  }

  @Test
  void unresolvedNameFailsAsConnect() {
    for (HostLookup lookup :
        List.<HostLookup>of(
            host -> List.of(),
            host -> {
              throw new UnknownHostException(host);
            },
            host -> {
              throw new IllegalStateException(host);
            })) {
      OutboundClients clients = outbound(443, lookup).build();
      try (OutboundHttp http = clients.webhook()) {
        Attempts.assertFails(http, Attempts.hook(clients, 443), Reason.CONNECT);
      }
    }
  }

  /**
   * A conexão do pool é a que passou pela política e continua no endereço aprovado depois que o DNS
   * muda. Quando ela fecha, a conexão nova resolve de novo e é recusada.
   */
  @Test
  void pooledConnectionStaysOnTheApprovedAddressAndANewOneIsCheckedAgain() {
    AtomicReference<InetAddress> answer = new AtomicReference<>(STAND_IN);
    AtomicInteger lookups = new AtomicInteger();
    try (HookServer approved = HookServer.https(HookServer.keepingAlive());
        HookServer internal = HookServer.https("::1", approved.port(), HookServer.keepingAlive())) {
      OutboundClients clients =
          outbound(
                  approved.port(),
                  host -> {
                    lookups.incrementAndGet();
                    return List.of(answer.get());
                  })
              .build();
      OutboundUrl url = Attempts.hook(clients, approved.port());
      try (OutboundHttp http = clients.webhook()) {
        http.send(Attempts.post(url));
        answer.set(INTERNAL);
        approved.script(
            HookServer.closing(
                "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"));
        assertThat(http.send(Attempts.post(url))).isEqualTo(200);
        assertThat(approved.connections).hasValue(1);
        assertThat(lookups).hasValue(1);

        Attempts.assertFails(http, url, Reason.BLOCKED_ADDRESS);
      }
      assertThat(lookups).hasValue(2);
      assertThat(approved.connections).hasValue(1);
      assertThat(internal.connections).hasValue(0);
    }
  }

  /** SNI e {@code Host} com o nome da URL; endereço nenhum no pedido. */
  @Test
  void tlsAndHostHeaderCarryTheNameOfTheUrl() {
    try (HookServer server = HookServer.https(HookServer.keepingAlive())) {
      OutboundClients clients = outbound(server.port(), host -> List.of(STAND_IN)).build();
      try (OutboundHttp http = clients.webhook()) {
        http.send(Attempts.post(Attempts.hook(clients, server.port())));
        Attempts.assertFails(
            http, clients.read("https://other.example.com:" + server.port() + "/"), Reason.TLS);
      }
      assertThat(server.serverNames).containsExactly(HOST);
      assertThat(server.requests)
          .singleElement()
          .asString()
          .startsWith("POST /okei?x=1 HTTP/1.1\r\n")
          .contains("\r\nHost: " + HOST + ":" + server.port() + "\r\n")
          .doesNotContain("127.0.0.1");
    }
  }

  /** Toda resposta 3xx é a falha da tentativa, com o código e sem o destino. */
  @ParameterizedTest
  @ValueSource(ints = {300, 301, 302, 303, 304, 305, 306, 307, 308, 309, 399})
  void redirectFailsWithOnlyTheStatus(int status) {
    AtomicInteger lookups = new AtomicInteger();
    try (HookServer target = HookServer.https(HookServer.keepingAlive());
        HookServer redirecting =
            HookServer.https(
                HookServer.closing(
                    "HTTP/1.1 "
                        + status
                        + " x\r\nLocation: https://"
                        + TestTls.REBINDING_HOST
                        + ":"
                        + target.port()
                        + "/next\r\nContent-Length: 0\r\n\r\n"))) {
      OutboundClients clients =
          outbound(
                  redirecting.port(),
                  host -> {
                    lookups.incrementAndGet();
                    return List.of(STAND_IN);
                  })
              .ports(redirecting.port(), target.port())
              .build();
      try (OutboundHttp http = clients.webhook()) {
        OutboundException failure =
            Attempts.failure(http, Attempts.hook(clients, redirecting.port()));
        assertThat(failure.reason()).isEqualTo(Reason.REDIRECT);
        assertThat(failure.status()).hasValue(status);
        assertThat(failure).hasMessage("outbound attempt failed: redirect " + status);
      }
      assertThat(redirecting.connections).hasValue(1);
      assertThat(target.connections).hasValue(0);
      assertThat(lookups).hasValue(1);
    }
  }
}
