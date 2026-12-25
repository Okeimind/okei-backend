package io.github.okeimind.shared.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.github.okeimind.shared.adapters.tsa.TestTls;
import io.github.okeimind.shared.outbound.OutboundException.Reason;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;

/**
 * Prazo total, tetos da resposta e o que o cliente não faz: proxy, nova tentativa, cookie e
 * descompressão. Os prazos usam escala reduzida, e nenhum caso decide pelo relógio: o receptor que
 * goteja termina a resposta se ninguém o cortar, e a espera sem fim é cortada pelo teste.
 */
class OutboundHttpIT {

  private static final InetAddress STAND_IN = TestOutbound.address("127.0.0.1");
  private static final Duration SHORT = Duration.ofSeconds(1);

  /** Bem maior que o prazo total: se um entrar na conta do outro, a tentativa passa do limite. */
  private static final Duration LONG_CONNECT = Duration.ofSeconds(20);

  /** Folga para a máquina carregada, abaixo de {@link #LONG_CONNECT}. */
  private static final Duration LIMIT = Duration.ofSeconds(10);

  private static final Duration HANG = Duration.ofSeconds(30);
  private static final int CEILING = 64 * 1024;

  private static TestOutbound outbound(int port) {
    return TestOutbound.outsideLocalMode()
        .ports(port)
        .lookup(host -> List.of(STAND_IN))
        .asPublic(STAND_IN)
        .tls(TestTls.get().client);
  }

  private static OutboundHttp exchanging(OutboundClients clients, int maxBody) {
    return clients.open(
        OutboundUse.TSA,
        new OutboundLimits(
            Duration.ofSeconds(10),
            Duration.ofSeconds(3),
            Duration.ofSeconds(10),
            maxBody,
            32,
            128));
  }

  // Prazo total

  /** Um byte a cada 100 ms, por 4 s: cada leitura chega dentro do prazo do soquete. */
  @ParameterizedTest
  @ValueSource(strings = {"status line", "headers", "body"})
  void drippedResponseIsCutByTheTotalDeadline(String part) {
    HookServer.Script script =
        out -> {
          String start =
              switch (part) {
                case "status line" -> "";
                case "headers" -> "HTTP/1.1 200 OK\r\nX-A: ";
                default -> "HTTP/1.1 200 OK\r\nContent-Length: 40\r\n\r\n";
              };
          String dripped =
              switch (part) {
                case "status line" -> "HTTP/1.1 200 " + "o".repeat(27);
                default -> "a".repeat(40);
              };
          HookServer.ascii(out, start);
          for (char c : dripped.toCharArray()) {
            Thread.sleep(100);
            HookServer.ascii(out, String.valueOf(c));
          }
          HookServer.ascii(out, part.equals("body") ? "" : "\r\nContent-Length: 0\r\n\r\n");
          return true;
        };
    try (HookServer server = HookServer.https(script)) {
      OutboundClients clients =
          outbound(server.port()).attempt(SHORT).connect(LONG_CONNECT).build();
      try (OutboundHttp http = clients.webhook()) {
        Attempts.assertFails(http, Attempts.hook(clients, server.port()), Reason.TIMEOUT);
      }
      // Controle: com prazo maior que o gotejamento, a mesma resposta chega inteira.
      OutboundClients patient = outbound(server.port()).attempt(Duration.ofSeconds(60)).build();
      try (OutboundHttp http = patient.webhook()) {
        assertThat(http.send(Attempts.post(Attempts.hook(patient, server.port())))).isEqualTo(200);
      }
    }
  }

  @Test
  void receiverThatNeverAnswersOrNeverFinishesTheTlsHandshakeIsCut() throws Exception {
    try (HookServer mute =
            HookServer.https(out -> {
              Thread.sleep(HANG);
              return false;
            });
        ServerSocket withoutTls = new ServerSocket(0, 50, STAND_IN)) {
      for (int port : new int[] {mute.port(), withoutTls.getLocalPort()}) {
        OutboundClients clients = outbound(port).attempt(SHORT).build();
        try (OutboundHttp http = clients.webhook()) {
          assertTimeoutPreemptively(
              HANG, () -> Attempts.assertFails(http, Attempts.hook(clients, port), Reason.TIMEOUT));
        }
      }
    }
  }

  /** A consulta travada não se interrompe; a tentativa volta no prazo mesmo assim. */
  @Test
  void hungNameLookupIsCutByTheTotalDeadline() {
    CountDownLatch release = new CountDownLatch(1);
    try (HookServer server = HookServer.https(HookServer.keepingAlive())) {
      OutboundClients clients =
          outbound(server.port())
              .attempt(SHORT)
              .connect(LONG_CONNECT)
              .lookup(host -> {
                awaitUninterruptibly(release);
                return List.of(STAND_IN);
              })
              .build();
      try (OutboundHttp http = clients.webhook()) {
        assertTimeoutPreemptively(
            LIMIT,
            () ->
                Attempts.assertFails(http, Attempts.hook(clients, server.port()), Reason.TIMEOUT));
      } finally {
        release.countDown();
      }
      assertThat(server.connections).hasValue(0);
    }
  }

  private static void awaitUninterruptibly(CountDownLatch latch) {
    boolean done = false;
    while (!done) {
      try {
        latch.await();
        done = true;
      } catch (InterruptedException e) {
        // a consulta do sistema também ignora a interrupção
      }
    }
  }

  /**
   * O maior número de endereços aceito, todos sem resposta. O prazo total corta a conexão em curso,
   * e nenhuma outra abre: só a segunda já passaria do limite.
   */
  @Test
  void manyUnreachableAddressesShareTheTotalDeadline() throws IOException {
    try (ServerSocket full = new ServerSocket(0, 1, STAND_IN)) {
      List<Socket> queued = Attempts.fillBacklog(full.getLocalPort());
      try {
        OutboundClients clients =
            outbound(full.getLocalPort())
                .attempt(SHORT)
                .connect(LONG_CONNECT)
                .lookup(host -> Collections.nCopies(OutboundGuard.MAX_ADDRESSES, STAND_IN))
                .build();
        try (OutboundHttp http = clients.webhook()) {
          assertTimeoutPreemptively(
              LIMIT,
              () ->
                  Attempts.assertFails(
                      http, Attempts.hook(clients, full.getLocalPort()), Reason.TIMEOUT));
        }
      } finally {
        for (Socket socket : queued) {
          socket.close();
        }
      }
    }
  }

  // Tetos da resposta

  /** Resposta de 1 GiB: o corpo é lido até o teto, e a conexão fecha sem ler o resto. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void oneGibibyteResponseIsReadOnlyUpToTheCeiling(boolean discarding) throws Exception {
    long gibibyte = 1L << 30;
    CountDownLatch cut = new CountDownLatch(1);
    try (HookServer server = HookServer.https(HookServer.keepingAlive())) {
      server.script(out -> {
        try {
          HookServer.ascii(
              out, "HTTP/1.1 200 OK\r\nX-A: b\r\nContent-Length: " + gibibyte + "\r\n\r\n");
          write(server, out, gibibyte);
        } finally {
          cut.countDown();
        }
        return true;
      });
      OutboundClients clients = outbound(server.port()).attempt(Duration.ofSeconds(60)).build();
      OutboundUrl url = Attempts.hook(clients, server.port());
      if (discarding) {
        try (OutboundHttp http = clients.webhook()) {
          assertThat(http.send(Attempts.post(url))).isEqualTo(200);
          assertThat(cut.await(30, TimeUnit.SECONDS)).isTrue();
          server.script(HookServer.keepingAlive());
          assertThat(http.send(Attempts.post(url))).isEqualTo(200);
        }
        assertThat(server.connections).as("a primeira conexão não volta ao pool").hasValue(2);
      } else {
        try (OutboundHttp http = exchanging(clients, CEILING)) {
          OutboundException failure =
              catchThrowableOfType(
                  OutboundException.class, () -> http.exchange(Attempts.post(url)));
          assertThat(failure.reason()).isEqualTo(Reason.RESPONSE_TOO_LARGE);
          assertThat(cut.await(30, TimeUnit.SECONDS)).isTrue();
        }
      }
      // O que passa do teto é só o que coube nos buffers da rede.
      assertThat(server.written.get()).isLessThan(32L * 1024 * 1024);
    }
  }

  private static void write(HookServer server, OutputStream out, long bytes) throws IOException {
    byte[] block = new byte[CEILING];
    for (long sent = 0; sent < bytes; sent += block.length) {
      out.write(block);
      server.written.addAndGet(block.length);
    }
    out.flush();
  }

  /** Sem {@code Content-Length}, o teto vale igual. */
  @Test
  void chunkedBodyOverTheCeilingFailsWhenTheCallerNeedsIt() {
    HookServer.Script script =
        out -> {
          HookServer.ascii(out, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n");
          for (int i = 0; i < 64; i++) {
            HookServer.ascii(out, "800\r\n" + "a".repeat(0x800) + "\r\n");
          }
          HookServer.ascii(out, "0\r\n\r\n");
          return true;
        };
    try (HookServer server = HookServer.https(script)) {
      OutboundClients clients = outbound(server.port()).build();
      OutboundUrl url = Attempts.hook(clients, server.port());
      try (OutboundHttp http = exchanging(clients, CEILING);
          OutboundHttp larger = exchanging(clients, 2 * CEILING)) {
        assertThat(
                catchThrowableOfType(
                        OutboundException.class, () -> http.exchange(Attempts.post(url)))
                    .reason())
            .isEqualTo(Reason.RESPONSE_TOO_LARGE);
        assertThat(larger.exchange(Attempts.post(url)).body()).hasSize(2 * CEILING);
      }
    }
  }

  @Test
  void responseHeadersHaveACeilingOfCountAndOfSize() {
    String ok = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n";
    try (HookServer server = HookServer.https(HookServer.keepingAlive())) {
      OutboundClients clients = outbound(server.port()).build();
      OutboundUrl url = Attempts.hook(clients, server.port());
      try (OutboundHttp http = clients.webhook()) {
        // Controle: 100 cabeçalhos, somando menos de 16 KiB
        server.script(HookServer.closing(ok + "X-A: b\r\n".repeat(98) + "\r\n"));
        assertThat(http.send(Attempts.post(url))).isEqualTo(200);

        for (String headers :
            List.of(
                "X-A: b\r\n".repeat(99),
                "X-A: " + "b".repeat(17 * 1024) + "\r\n",
                ("X-A: " + "b".repeat(1024) + "\r\n").repeat(17),
                // Só o nome é grande: ele conta no teto como o valor.
                ("X-" + "a".repeat(1024) + ": b\r\n").repeat(17))) {
          server.script(HookServer.closing(ok + headers + "\r\n"));
          Attempts.assertFails(http, url, Reason.RESPONSE_TOO_LARGE);
        }
      }
    }
  }

  // Processo filho

  /**
   * Bomba de descompressão num processo com menos memória que o corpo expandido. O corpo comprimido
   * cabe no teto e é lido inteiro como veio, por isso a conexão é reaproveitada; expandido,
   * passaria do teto e a conexão fecharia.
   */
  @Test
  void compressedBodyIsReadAsItCame() throws Exception {
    assertThat(OutboundChild.bombBytes()).hasSizeLessThan(CEILING);
    assertThat(child("bomb", "-Xmx48m")).isEqualTo("status=200,200 connections=1 raw=true");
  }

  @Test
  void proxiesOfTheJvmPropertiesAreIgnored() throws Exception {
    assertThat(child("proxies")).isEqualTo("control=failed,1 status=200 proxied=0 requests=1");
  }

  @Test
  void tlsOlderThan12IsRefused() throws Exception {
    assertThat(child("old-tls")).isEqualTo("control=TLSv1.1 reason=tls");
  }

  /** Roda um caso do {@link OutboundChild} e devolve a última linha que ele escreveu. */
  private static String child(String name, String... options) throws Exception {
    List<String> command = new java.util.ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.addAll(List.of(options));
    command.add(OutboundChild.class.getName());
    command.add(name);
    ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
    builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
    Process process = builder.start();
    try {
      Thread watchdog =
          Thread.ofPlatform()
              .daemon()
              .start(() -> {
                try {
                  if (!process.waitFor(120, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                  }
                } catch (InterruptedException e) {
                  // o teste terminou
                }
              });
      String output =
          new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
      int exit = process.waitFor();
      watchdog.interrupt();
      assertThat(exit).as(output).isZero();
      return output.substring(output.lastIndexOf('\n') + 1);
    } finally {
      process.destroyForcibly();
    }
  }

  // O pedido e a conexão

  @Test
  void requestCarriesTheFixedUserAgentAndNoNegotiation() {
    HookServer.Script withCookie =
        out -> {
          HookServer.ascii(
              out, "HTTP/1.1 200 OK\r\nSet-Cookie: a=b; Path=/\r\nContent-Length: 2\r\n\r\nok");
          return true;
        };
    try (HookServer server = HookServer.https(withCookie)) {
      OutboundClients clients = outbound(server.port()).build();
      OutboundUrl url = Attempts.hook(clients, server.port());
      try (OutboundHttp http = clients.webhook()) {
        http.send(
            new OutboundPost(
                url,
                "application/json",
                Map.of("X-Evento", "abc"),
                "{}".getBytes(StandardCharsets.UTF_8)));
        http.send(Attempts.post(url));
      }
      assertThat(server.connections).as("conexão reaproveitada").hasValue(1);
      assertThat(server.requests).hasSize(2);
      assertThat(server.requests.getFirst())
          .contains("\r\nUser-Agent: Okeimind/1.0\r\n")
          .contains("\r\nContent-Type: application/json\r\n")
          .contains("\r\nContent-Length: 2\r\n")
          .contains("\r\nX-Evento: abc\r\n");
      for (String request : server.requests) {
        assertThat(request.toLowerCase(java.util.Locale.ROOT))
            .doesNotContain("accept-encoding", "cookie", "upgrade", "expect", "authorization");
      }
    }
  }

  /** Nenhuma nova tentativa, nem na conexão cortada nem no 503 com {@code Retry-After}. */
  @Test
  void theClientNeverRetries() {
    try (HookServer server = HookServer.https(out -> false)) {
      OutboundClients clients = outbound(server.port()).build();
      OutboundUrl url = Attempts.hook(clients, server.port());
      try (OutboundHttp http = clients.webhook()) {
        Attempts.assertFails(http, url, Reason.CONNECT);
        assertThat(server.requests).hasSize(1);

        server.script(
            HookServer.closing("HTTP/1.1 503 x\r\nRetry-After: 0\r\nContent-Length: 0\r\n\r\n"));
        assertThat(http.send(Attempts.post(url))).isEqualTo(503);
        assertThat(server.requests).hasSize(2);
      }
    }
  }

  @Test
  void closedClientFailsAsAnyOtherAttempt() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    try (HookServer server = HookServer.https(HookServer.keepingAlive())) {
      OutboundClients clients = outbound(server.port()).registry(registry).build();
      OutboundUrl url = Attempts.hook(clients, server.port());
      OutboundHttp http = clients.webhook();
      assertThat(http.send(Attempts.post(url))).isEqualTo(200);
      http.close();

      Attempts.assertFails(http, url, Reason.CONNECT);
      assertThat(
              catchThrowableOfType(OutboundException.class, () -> http.exchange(Attempts.post(url)))
                  .reason())
          .isEqualTo(Reason.CONNECT);
      assertThat(server.requests).hasSize(1);
      assertThat(
              registry
                  .get("okei.outbound.failures")
                  .tags("client", "webhook", "reason", "connect")
                  .counter()
                  .count())
          .isEqualTo(2);
    }
  }

  /** O cliente fechado no meio da troca: a tentativa em curso também sai como falha comum. */
  @Test
  void closingTheClientEndsTheAttemptInProgress() {
    CountDownLatch asked = new CountDownLatch(1);
    HookServer.Script mute =
        out -> {
          asked.countDown();
          Thread.sleep(HANG);
          return false;
        };
    try (HookServer server = HookServer.https(mute)) {
      OutboundClients clients = outbound(server.port()).attempt(Duration.ofSeconds(60)).build();
      OutboundHttp http = clients.webhook();
      Thread closing =
          Thread.ofVirtual()
              .start(() -> {
                try {
                  asked.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                http.close();
              });
      assertTimeoutPreemptively(
          HANG,
          () -> {
            Attempts.assertFails(http, Attempts.hook(clients, server.port()), Reason.CONNECT);
            closing.join();
          });
    }
  }

  /** O cliente de produção confia só na cadeia do sistema. */
  @Test
  void certificateOutsideTheSystemChainFailsAsTls() {
    try (HookServer server = HookServer.https(HookServer.keepingAlive())) {
      OutboundProperties properties =
          new OutboundProperties(
              Duration.ofSeconds(10),
              Duration.ofSeconds(3),
              32,
              128,
              DataSize.ofKilobytes(64),
              DataSize.ofKilobytes(16),
              100,
              2048,
              java.util.Set.of(443),
              true);
      OutboundClients clients =
          new OutboundClients(properties, true, HostLookup.system(), new SimpleMeterRegistry());
      try (OutboundHttp http = clients.webhook()) {
        Attempts.assertFails(
            http, clients.read("https://127.0.0.1:" + server.port() + "/"), Reason.TLS);
      }
      assertThat(server.requests).isEmpty();
    }
  }

  @Test
  void connectionRefusedFailsAsConnect() throws IOException {
    int port;
    try (ServerSocket socket = new ServerSocket(0, 1, STAND_IN)) {
      port = socket.getLocalPort();
    }
    OutboundClients clients = outbound(port).build();
    try (OutboundHttp http = clients.webhook()) {
      Attempts.assertFails(http, Attempts.hook(clients, port), Reason.CONNECT);
    }
  }
}
