package io.github.okeimind.shared.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.okeimind.shared.adapters.tsa.TestTls;
import io.github.okeimind.shared.outbound.OutboundException.Reason;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Apoio dos testes que mandam pedidos pelo cliente de saída. */
final class Attempts {

  private Attempts() {}

  static OutboundPost post(OutboundUrl url) {
    return new OutboundPost(
        url, "application/json", Map.of(), "{}".getBytes(StandardCharsets.UTF_8));
  }

  static OutboundUrl hook(OutboundClients clients, int port) {
    return clients.read("https://" + TestTls.HOOKS_HOST + ":" + port + "/okei?x=1");
  }

  static OutboundException failure(OutboundHttp http, OutboundUrl url) {
    return assertThrows(OutboundException.class, () -> http.send(post(url)));
  }

  /**
   * Enche a fila de conexões da porta, para a próxima ficar sem resposta. Quem chama fecha as
   * conexões devolvidas.
   */
  static List<Socket> fillBacklog(int port) throws IOException {
    List<Socket> sockets = new ArrayList<>();
    for (int i = 0; i < 64; i++) {
      Socket socket = new Socket();
      try {
        socket.connect(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), port), 100);
        sockets.add(socket);
      } catch (SocketTimeoutException e) {
        socket.close();
        return sockets;
      }
    }
    throw new IllegalStateException("could not fill the connection backlog");
  }

  /** Falha com o motivo dado, sem causa e com a mensagem fixa. */
  static void assertFails(OutboundHttp http, OutboundUrl url, Reason reason) {
    OutboundException failure = failure(http, url);
    assertThat(failure.reason()).isEqualTo(reason);
    assertThat(failure).hasNoCause();
    assertThat(failure.getSuppressed()).isEmpty();
    assertThat(failure).hasMessageStartingWith("outbound attempt failed: " + reason.value());
  }
}
