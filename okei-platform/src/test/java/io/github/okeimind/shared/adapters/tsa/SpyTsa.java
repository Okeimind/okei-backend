package io.github.okeimind.shared.adapters.tsa;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import javax.net.ssl.SSLContext;
import org.bouncycastle.tsp.TimeStampRequest;
import org.jspecify.annotations.Nullable;

/**
 * TSA-espiã: servidor HTTP ou HTTPS no loopback, numa porta livre, que guarda cada pedido recebido
 * (corpo e cabeçalhos) e responde pelo comportamento programado no teste.
 */
final class SpyTsa implements AutoCloseable {

  static final String PATH = "/tsa";

  /** Pedido recebido pela espiã. */
  record Received(byte[] body, Map<String, List<String>> headers) {
    TimeStampRequest timestampRequest() {
      try {
        return new TimeStampRequest(body);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    @Nullable String authorization() {
      List<String> values = headers.get("Authorization");
      return values == null || values.isEmpty() ? null : values.getFirst();
    }
  }

  /** Comportamento da espiã para um pedido. */
  @FunctionalInterface
  interface Behavior {
    void respond(HttpExchange exchange, Received request) throws Exception;
  }

  private final HttpServer server;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final List<Received> received = new CopyOnWriteArrayList<>();
  private volatile Behavior behavior;
  private final String scheme;

  private SpyTsa(HttpServer server, String scheme, Behavior behavior) {
    this.server = server;
    this.scheme = scheme;
    this.behavior = behavior;
    server.setExecutor(executor);
    server.createContext("/", this::handle);
    server.start();
  }

  static SpyTsa http(Behavior behavior) {
    try {
      return new SpyTsa(
          HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 100),
          "http",
          behavior);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static SpyTsa https(SSLContext serverContext, Behavior behavior) {
    return https(
        serverContext, behavior, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
  }

  /** Espiã HTTPS no endereço e na porta dados. */
  static SpyTsa https(SSLContext serverContext, Behavior behavior, InetSocketAddress address) {
    try {
      HttpsServer server = HttpsServer.create(address, 100);
      server.setHttpsConfigurator(new HttpsConfigurator(serverContext));
      return new SpyTsa(server, "https", behavior);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Responde 200 com o corpo que a função monta a partir do pedido. */
  static Behavior reply(Function<TimeStampRequest, byte[]> responder) {
    return (exchange, request) ->
        send(
            exchange,
            200,
            "application/timestamp-reply",
            responder.apply(request.timestampRequest()));
  }

  /** Responde com o status, os cabeçalhos e o corpo dados. */
  static Behavior status(int status, Map<String, String> headers, byte[] body) {
    return (exchange, request) -> {
      headers.forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
      send(exchange, status, null, body);
    };
  }

  void behavior(Behavior next) {
    this.behavior = next;
  }

  URI uri() {
    return URI.create(scheme + "://127.0.0.1:" + port() + PATH);
  }

  /** URL com o nome dado no lugar do endereço. */
  URI uri(String host) {
    return URI.create(scheme + "://" + host + ":" + port() + PATH);
  }

  int port() {
    return server.getAddress().getPort();
  }

  List<Received> received() {
    return List.copyOf(received);
  }

  void clear() {
    received.clear();
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      byte[] body = exchange.getRequestBody().readAllBytes();
      Headers headers = exchange.getRequestHeaders();
      Received request = new Received(body, Map.copyOf(headers));
      received.add(request);
      try {
        behavior.respond(exchange, request);
      } catch (IOException e) {
        // o cliente fechou a conexão; nada a fazer
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
  }

  static void send(HttpExchange exchange, int status, @Nullable String contentType, byte[] body)
      throws IOException {
    if (contentType != null) {
      exchange.getResponseHeaders().set("Content-Type", contentType);
    }
    exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    if (body.length > 0) {
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(body);
      }
    }
  }

  @Override
  public void close() {
    server.stop(0);
    executor.close();
  }
}
