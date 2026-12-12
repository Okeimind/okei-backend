package io.github.okeimind.devtools;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Servidor HTTP da TSA ou da LCR de teste. Escuta no endereço de loopback, salvo quando o chamador
 * pede outro endereço (no contêiner do ambiente local, {@code 0.0.0.0}).
 *
 * <p>Para a LCR, o servidor é criado antes da AC, porque a URL da LCR vai gravada nos certificados:
 * com a porta 0, {@link #bind(int)} escolhe uma porta livre e {@link #baseUri()} informa o endereço
 * a usar em {@link PkiOptions}.
 */
public final class DevPkiHttpServer implements AutoCloseable {

  public static final String TSA_PATH = "/tsa";
  public static final String TIMESTAMP_QUERY = "application/timestamp-query";
  public static final String TIMESTAMP_REPLY = "application/timestamp-reply";
  public static final String PKIX_CRL = "application/pkix-crl";

  private static final int MAX_REQUEST_BYTES = 64 * 1024;

  private final HttpServer server;
  private final ExecutorService executor;
  private boolean started;

  private DevPkiHttpServer(HttpServer server, ExecutorService executor) {
    this.server = server;
    this.executor = executor;
  }

  /** Reserva a porta no loopback, sem atender ainda. Porta 0 escolhe uma porta livre. */
  public static DevPkiHttpServer bind(int port) throws IOException {
    return bind(InetAddress.getLoopbackAddress(), port);
  }

  /** Reserva a porta no endereço dado, sem atender ainda. Porta 0 escolhe uma porta livre. */
  public static DevPkiHttpServer bind(InetAddress address, int port) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress(address, port), 0);
    ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    server.setExecutor(executor);
    return new DevPkiHttpServer(server, executor);
  }

  /** Sobe a TSA em {@code POST /tsa}, no loopback. */
  public static DevPkiHttpServer startTsa(int port, DevTsa tsa) throws IOException {
    return startTsa(InetAddress.getLoopbackAddress(), port, tsa);
  }

  /** Sobe a TSA em {@code POST /tsa}, no endereço dado. */
  public static DevPkiHttpServer startTsa(InetAddress address, int port, DevTsa tsa)
      throws IOException {
    DevPkiHttpServer server = bind(address, port);
    server.server.createContext(TSA_PATH, new TsaHandler(tsa));
    server.start();
    return server;
  }

  /** Atende as LCRs em {@code GET /crl/root.crl} e {@code GET /crl/intermediate.crl}. */
  public DevPkiHttpServer startCrls(CrlPublisher crls) {
    server.createContext(CrlPublisher.ROOT_CRL_PATH, new CrlHandler(crls::rootCrl));
    server.createContext(CrlPublisher.INTERMEDIATE_CRL_PATH, new CrlHandler(crls::intermediateCrl));
    start();
    return this;
  }

  public int port() {
    return server.getAddress().getPort();
  }

  /** Endereço e porta em que o servidor escuta. */
  public InetSocketAddress address() {
    return server.getAddress();
  }

  /** Endereço base, com o nome {@code localhost}. */
  public URI baseUri() {
    return URI.create("http://localhost:" + port());
  }

  /** URL da TSA, para o {@code OnlineTSPSource}. */
  public URI tsaUri() {
    return baseUri().resolve(TSA_PATH);
  }

  private synchronized void start() {
    if (started) {
      throw new IllegalStateException("server already started");
    }
    server.start();
    started = true;
  }

  @Override
  public void close() {
    server.stop(0);
    executor.close();
  }

  private record TsaHandler(DevTsa tsa) implements HttpHandler {
    @Override
    public void handle(HttpExchange exchange) throws IOException {
      try (exchange) {
        if (!TSA_PATH.equals(exchange.getRequestURI().getPath())) {
          send(exchange, 404, null, new byte[0]);
          return;
        }
        if (!"POST".equals(exchange.getRequestMethod())) {
          exchange.getResponseHeaders().set("Allow", "POST");
          send(exchange, 405, null, new byte[0]);
          return;
        }
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.strip().startsWith(TIMESTAMP_QUERY)) {
          send(exchange, 415, null, new byte[0]);
          return;
        }
        byte[] request = readLimited(exchange.getRequestBody());
        if (request == null) {
          send(exchange, 413, null, new byte[0]);
          return;
        }
        send(exchange, 200, TIMESTAMP_REPLY, tsa.respond(request));
      }
    }
  }

  private record CrlHandler(Supplier<byte[]> crl) implements HttpHandler {
    @Override
    public void handle(HttpExchange exchange) throws IOException {
      try (exchange) {
        String method = exchange.getRequestMethod();
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
          exchange.getResponseHeaders().set("Allow", "GET, HEAD");
          send(exchange, 405, null, new byte[0]);
          return;
        }
        if (!exchange.getHttpContext().getPath().equals(exchange.getRequestURI().getPath())) {
          send(exchange, 404, null, new byte[0]);
          return;
        }
        if ("HEAD".equals(method)) {
          exchange.getResponseHeaders().set("Content-Type", PKIX_CRL);
          exchange.sendResponseHeaders(200, -1);
          return;
        }
        send(exchange, 200, PKIX_CRL, crl.get());
      }
    }
  }

  private static byte @Nullable [] readLimited(InputStream body) throws IOException {
    byte[] bytes = body.readNBytes(MAX_REQUEST_BYTES + 1);
    return bytes.length > MAX_REQUEST_BYTES ? null : bytes;
  }

  private static void send(
      HttpExchange exchange, int status, @Nullable String contentType, byte[] body)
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
}
