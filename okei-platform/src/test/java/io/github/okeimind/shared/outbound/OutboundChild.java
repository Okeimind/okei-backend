package io.github.okeimind.shared.outbound;

import io.github.okeimind.shared.adapters.tsa.TestTls;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.Security;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.springframework.util.unit.DataSize;

/**
 * Casos que mudam a JVM inteira, rodados num processo filho: memória limitada, proxies nas
 * propriedades do sistema e TLS antigo religado. Cada caso escreve uma linha com o que observou.
 */
final class OutboundChild {

  /** Tamanho descomprimido da bomba, acima da memória do processo filho. */
  static final int BOMB_BYTES = 56 * 1024 * 1024;

  private OutboundChild() {}

  public static void main(String[] args) throws Exception {
    String result =
        switch (args[0]) {
          case "bomb" -> bomb();
          case "proxies" -> proxies();
          case "old-tls" -> oldTls();
          default -> throw new IllegalArgumentException("unknown case");
        };
    System.out.println(result);
    System.exit(0);
  }

  private static OutboundClients clients(int port) {
    return TestOutbound.outsideLocalMode()
        .ports(port)
        .lookup(host -> List.of(TestOutbound.address("127.0.0.1")))
        .asPublic(TestOutbound.address("127.0.0.1"))
        .tls(TestTls.get().client)
        .build();
  }

  static byte[] bombBytes() throws IOException {
    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
      byte[] zeros = new byte[64 * 1024];
      for (int sent = 0; sent < BOMB_BYTES; sent += zeros.length) {
        gzip.write(zeros);
      }
    }
    return compressed.toByteArray();
  }

  static HookServer.Script gzip(byte[] body) {
    return out -> {
      HookServer.ascii(
          out,
          "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: "
              + body.length
              + "\r\n\r\n");
      out.write(body);
      out.flush();
      return true;
    };
  }

  /** A mesma bomba no modo que descarta o corpo e no que o devolve. */
  private static String bomb() throws IOException {
    byte[] bomb = bombBytes();
    try (HookServer server = HookServer.https(gzip(bomb))) {
      OutboundClients clients = clients(server.port());
      OutboundUrl url = Attempts.hook(clients, server.port());
      int first;
      int second;
      try (OutboundHttp http = clients.webhook()) {
        first = http.send(Attempts.post(url));
        second = http.send(Attempts.post(url));
      }
      int connections = server.connections.get();
      byte[] body;
      try (OutboundHttp http =
          clients.open(
              OutboundUse.TSA,
              new OutboundLimits(
                  Duration.ofSeconds(10),
                  Duration.ofSeconds(3),
                  Duration.ofSeconds(10),
                  (int) DataSize.ofKilobytes(256).toBytes(),
                  32,
                  128))) {
        body = http.exchange(Attempts.post(url)).body();
      }
      return "status=%d,%d connections=%d raw=%s"
          .formatted(first, second, connections, java.util.Arrays.equals(bomb, body));
    }
  }

  /** Proxies HTTP e SOCKS nas propriedades da JVM, sem exceção para o loopback. */
  private static String proxies() throws Exception {
    AtomicInteger proxied = new AtomicInteger();
    InetAddress loopback = TestOutbound.address("127.0.0.1");
    try (ServerSocket proxy = new ServerSocket(0, 50, loopback);
        HookServer server = HookServer.https(HookServer.keepingAlive())) {
      Thread.ofPlatform()
          .daemon()
          .start(() -> {
            while (true) {
              try (Socket accepted = proxy.accept()) {
                proxied.incrementAndGet();
              } catch (IOException e) {
                return;
              }
            }
          });
      String port = Integer.toString(proxy.getLocalPort());
      for (String scheme : List.of("http", "https")) {
        System.setProperty(scheme + ".proxyHost", "127.0.0.1");
        System.setProperty(scheme + ".proxyPort", port);
      }
      System.setProperty("http.nonProxyHosts", "");
      System.setProperty("socksProxyHost", "127.0.0.1");
      System.setProperty("socksProxyPort", port);
      System.setProperty("socksNonProxyHosts", "");

      // Controle: o soquete comum do JDK vai ao proxy SOCKS.
      String common;
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress(loopback, server.port()), 3000);
        common = "connected";
      } catch (IOException e) {
        common = "failed";
      }
      int before = proxied.get();
      OutboundClients clients = clients(server.port());
      int status;
      try (OutboundHttp http = clients.webhook()) {
        status = http.send(Attempts.post(Attempts.hook(clients, server.port())));
      }
      return "control=%s,%d status=%d proxied=%d requests=%d"
          .formatted(common, before, status, proxied.get() - before, server.requests.size());
    }
  }

  /** Servidor que só fala TLS 1.1, com a versão religada na JVM. */
  private static String oldTls() throws Exception {
    Security.setProperty("jdk.tls.disabledAlgorithms", "");
    Security.setProperty("jdk.certpath.disabledAlgorithms", "");
    InetAddress loopback = TestOutbound.address("127.0.0.1");
    try (SSLServerSocket server =
        (SSLServerSocket)
            TestTls.get().server.getServerSocketFactory().createServerSocket(0, 50, loopback)) {
      server.setEnabledProtocols(new String[] {"TLSv1.1"});
      Thread.ofPlatform()
          .daemon()
          .start(() -> {
            while (true) {
              try {
                SSLSocket socket = (SSLSocket) server.accept();
                Thread.ofPlatform()
                    .daemon()
                    .start(() -> {
                      try (socket) {
                        socket.startHandshake();
                        socket.getInputStream().read(new byte[2048]);
                        socket
                            .getOutputStream()
                            .write(
                                "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                      } catch (IOException e) {
                        // aperto de mão recusado
                      }
                    });
              } catch (IOException e) {
                return;
              }
            }
          });
      // Controle: um cliente que aceita a versão antiga fecha o aperto de mão.
      String control;
      try (SSLSocket socket =
          (SSLSocket)
              TestTls.get()
                  .client
                  .getSocketFactory()
                  .createSocket(loopback, server.getLocalPort())) {
        socket.setEnabledProtocols(new String[] {"TLSv1.1"});
        socket.startHandshake();
        control = socket.getSession().getProtocol();
      }
      OutboundClients clients = clients(server.getLocalPort());
      try (OutboundHttp http = clients.webhook()) {
        OutboundException failure =
            Attempts.failure(http, Attempts.hook(clients, server.getLocalPort()));
        return "control=%s reason=%s".formatted(control, failure.reason().value());
      }
    }
  }
}
