package io.github.okeimind.shared.outbound;

import io.github.okeimind.shared.adapters.tsa.TestTls;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLSocket;

/**
 * Receptor de teste no loopback, em soquete cru, com ou sem TLS. Conta as conexões aceitas, antes
 * do TLS, e guarda o cabeçalho de cada pedido e o nome pedido no SNI.
 */
final class HookServer implements AutoCloseable {

  /** Responde a um pedido. Devolve se a conexão continua aberta para o próximo. */
  @FunctionalInterface
  interface Script {
    boolean respond(OutputStream out) throws Exception;
  }

  private final ServerSocket socket;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  final AtomicInteger connections = new AtomicInteger();
  final List<String> requests = new CopyOnWriteArrayList<>();
  final List<String> serverNames = new CopyOnWriteArrayList<>();

  /** Bytes de corpo escritos pelo script que os conta. */
  final AtomicLong written = new AtomicLong();

  private volatile Script script;

  private HookServer(ServerSocket socket, Script script) {
    this.socket = socket;
    this.script = script;
    executor.submit(this::accept);
  }

  static HookServer https(Script script) {
    return https("127.0.0.1", 0, script);
  }

  static HookServer https(String address, int port, Script script) {
    try {
      return new HookServer(
          TestTls.get()
              .server
              .getServerSocketFactory()
              .createServerSocket(port, 200, InetAddress.ofLiteral(address)),
          script);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static HookServer http(Script script) {
    try {
      return new HookServer(new ServerSocket(0, 200, InetAddress.ofLiteral("127.0.0.1")), script);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Responde com o texto dado e fecha a conexão. */
  static Script closing(String response) {
    return out -> {
      ascii(out, response);
      return false;
    };
  }

  /** 200 sem corpo, com a conexão mantida. */
  static Script keepingAlive() {
    return out -> {
      ascii(out, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
      return true;
    };
  }

  static void ascii(OutputStream out, String text) throws IOException {
    out.write(text.getBytes(StandardCharsets.US_ASCII));
    out.flush();
  }

  void script(Script next) {
    script = next;
  }

  int port() {
    return socket.getLocalPort();
  }

  private Void accept() {
    while (true) {
      Socket connection;
      try {
        connection = socket.accept();
      } catch (IOException e) {
        return null;
      }
      connections.incrementAndGet();
      executor.submit(() -> serve(connection));
    }
  }

  private Void serve(Socket connection) {
    try (connection) {
      InputStream in = new BufferedInputStream(connection.getInputStream());
      OutputStream out = connection.getOutputStream();
      do {
        String head = readRequest(in);
        if (head == null) {
          return null;
        }
        if (connection instanceof SSLSocket tls
            && tls.getSession() instanceof ExtendedSSLSession session) {
          session
              .getRequestedServerNames()
              .forEach(name -> serverNames.add(((SNIHostName) name).getAsciiName()));
        }
        requests.add(head);
      } while (script.respond(out));
    } catch (Exception e) {
      // o cliente desistiu da conexão
    }
    return null;
  }

  /** O cabeçalho do pedido, com o corpo já consumido; nulo no fim da conexão. */
  private static String readRequest(InputStream in) throws IOException {
    StringBuilder head = new StringBuilder();
    while (head.indexOf("\r\n\r\n") < 0) {
      int next = in.read();
      if (next < 0) {
        return null;
      }
      head.append((char) next);
    }
    for (String line : head.toString().split("\r\n")) {
      if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
        in.readNBytes(Integer.parseInt(line.substring("content-length:".length()).strip()));
      }
    }
    return head.toString();
  }

  @Override
  public void close() {
    try {
      socket.close();
    } catch (IOException e) {
      // nada
    }
    executor.shutdownNow();
  }
}
