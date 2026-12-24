package io.github.okeimind.sealing.signer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * Endereços de origem fictícios, pela porta local de quem se conecta. Um sistema só dá mais de um
 * endereço de loopback sem configuração em alguns casos, e o macOS não é um deles.
 */
final class SourceAddresses implements Function<Socket, InetAddress> {

  private final Map<Integer, InetAddress> byPort = new ConcurrentHashMap<>();

  @Override
  public InetAddress apply(Socket accepted) {
    return byPort.getOrDefault(accepted.getPort(), accepted.getInetAddress());
  }

  /** Conexão TCP que o servidor vê como vinda de {@code source}. */
  Socket connect(String source, int port) throws IOException {
    Socket socket = new Socket();
    try {
      socket.bind(new InetSocketAddress("127.0.0.1", 0));
      byPort.put(socket.getLocalPort(), InetAddress.ofLiteral(source));
      socket.setSoTimeout(20_000);
      socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
      return socket;
    } catch (IOException e) {
      socket.close();
      throw e;
    }
  }

  SSLSocket connect(String source, int port, SSLContext context) throws IOException {
    Socket plain = connect(source, port);
    return (SSLSocket) context.getSocketFactory().createSocket(plain, "127.0.0.1", port, true);
  }

  /** Um pedido inteiro; vazio se o servidor não respondeu. */
  byte[] exchange(String source, int port, SSLContext context, byte[] message) throws IOException {
    try (SSLSocket socket = connect(source, port, context)) {
      socket.getOutputStream().write(message);
      socket.getOutputStream().flush();
      return SignerRig.drain(socket);
    }
  }
}
